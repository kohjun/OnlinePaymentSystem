import { useEffect, useState } from 'react';
import { CheckCircle2, CircleAlert, Copy, Landmark, Loader2, RefreshCw, X } from 'lucide-react';
import { api } from './api';
import type { CheckoutStatus } from './types';

/** 확인이 끝나지 않은 결제를 기억하는 자리. 알림에서 입금 대기 중인 결제를 다시 열 때도 쓴다. */
export const pendingCheckoutKey = (customerId: string) => `everysale.pendingCheckout:${customerId}`;

export function CheckoutRecovery({ customerId }: { customerId: string }) {
  const [result, setResult] = useState<CheckoutStatus>();
  const [error, setError] = useState(false);
  const [refresh, setRefresh] = useState(0);
  const [copied, setCopied] = useState(false);
  const [currentIntent, setCurrentIntent] = useState<string>();
  const [cancelling, setCancelling] = useState(false);
  const [cancelError, setCancelError] = useState<string>();
  const storageKey = pendingCheckoutKey(customerId);

  useEffect(() => {
    let stopped = false;
    let timer: ReturnType<typeof setTimeout>;
    const params = new URLSearchParams(window.location.search);
    let intentId = sessionStorage.getItem(storageKey);
    let initial: Promise<unknown> = Promise.resolve();
    const redirect = params.get('tossResult');
    if (redirect) {
      const returnedIntent = params.get('intentId');
      const paymentKey = params.get('paymentKey');
      const orderId = params.get('orderId');
      const amountText = params.get('amount');
      const amount = Number(amountText);
      if (returnedIntent) {
        intentId = returnedIntent;
        sessionStorage.setItem(storageKey, returnedIntent);
        if (redirect === 'success' && paymentKey && orderId && amountText && Number.isFinite(amount) && amount >= 0) {
          initial = api.confirmToss({ intentId: returnedIntent, paymentKey, orderId, amount });
        } else if (redirect === 'fail') {
          initial = api.cancelToss(returnedIntent);
        }
      }
      // Only the opaque intent reference survives navigation, never the provider payment key.
      window.history.replaceState({}, '', window.location.pathname);
    }
    if (!intentId) return;
    setCurrentIntent(intentId);
    setResult({ status: 'PENDING', terminal: false, phase: 'PAYMENT_RECONCILING' });
    async function poll() {
      if (stopped || !intentId) return;
      let delay = 5;
      try {
        const next = await api.tossIntentStatus(intentId);
        if (stopped) return;
        setError(false);
        setResult(next);
        if (next.terminal) {
          sessionStorage.removeItem(storageKey);
          return;
        }
        delay = next.status === 'WAITING_FOR_DEPOSIT'
          ? 12
          : Math.min(900, Math.max(3, next.retryAfterSeconds ?? 5));
      } catch {
        if (stopped) return;
        setError(true);
        delay = 15;
      }
      timer = setTimeout(() => void poll(), delay * 1000);
    }
    void initial.catch(() => { if (!stopped) setError(true); }).finally(() => void poll());
    return () => { stopped = true; clearTimeout(timer); };
  }, [storageKey, refresh]);

  async function cancelDeposit() {
    if (!currentIntent) return;
    setCancelling(true);
    setCancelError(undefined);
    try {
      await api.cancelToss(currentIntent);
      setRefresh(value => value + 1);
    } catch (failure) {
      setCancelError(failure instanceof Error ? failure.message : '결제를 취소하지 못했습니다.');
    } finally {
      setCancelling(false);
    }
  }

  if (!result) return null;
  const waitingForDeposit = result.status === 'WAITING_FOR_DEPOSIT';
  const title = error ? '거래 상태에 연결할 수 없습니다'
    : result.status === 'SUCCESS' ? '결제가 완료되었습니다'
      : waitingForDeposit ? '가상계좌가 발급되었습니다 · 입금 대기 중'
        : result.terminal ? '거래가 종료되었습니다'
          : result.phase === 'MANUAL_REVIEW' ? '운영팀 확인이 필요한 거래입니다'
            : result.phase === 'REFUND_RECONCILING' ? '환불 결과를 확인하고 있습니다'
              : result.phase === 'AWAITING_AUTHENTICATION' ? '결제 인증이 아직 확인되지 않았습니다'
                : '결제 결과를 확인하고 있습니다';
  const vaAccount = result.payment?.virtualAccountNumber;
  return <section className={`checkout-recovery${waitingForDeposit ? ' checkout-recovery--va' : ''}`} aria-live="polite" aria-label="거래 상태">
    {result.status === 'SUCCESS' ? <CheckCircle2 /> : waitingForDeposit ? <Landmark /> : result.terminal || error ? <CircleAlert /> : <Loader2 className="spin" />}
    <div>
      <strong>{title}</strong>
      {waitingForDeposit && result.payment ? (
        <div className="va-deposit-box">
          <span><strong>{result.payment.virtualAccountBank ?? '가상계좌'}</strong> {vaAccount}</span>
          {result.payment.amount != null && <span> · 입금액 {Number(result.payment.amount).toLocaleString('ko-KR')}원</span>}
          {result.payment.depositorName && <span> · 입금자 {result.payment.depositorName}</span>}
          {result.payment.virtualAccountDueDate && (
            <small> · 입금 기한 {new Date(result.payment.virtualAccountDueDate).toLocaleString('ko-KR')}</small>
          )}
          {vaAccount && (
            <button
              type="button"
              className="text-button"
              onClick={() => {
                void navigator.clipboard?.writeText(vaAccount);
                setCopied(true);
                setTimeout(() => setCopied(false), 2000);
              }}
            ><Copy />{copied ? '복사됨' : '계좌 복사'}</button>
          )}
          <button type="button" className="text-button" disabled={cancelling} onClick={() => void cancelDeposit()}>
            <X />{cancelling ? '취소하는 중' : '입금하지 않고 취소'}
          </button>
          <small>기한까지 입금하지 않으면 주문이 자동으로 취소됩니다. 이미 입금했다면 취소하지 말고 기다려 주세요.</small>
          {cancelError && <small role="alert">{cancelError}</small>}
        </div>
      ) : (
        result.terminal
          ? result.payment?.paymentMethod === 'VIRTUAL_ACCOUNT' && result.status !== 'SUCCESS' && result.message && <p>{result.message}</p>
          : <p>거래가 확인될 때까지 재결제하지 마세요.</p>
      )}
    </div>
    {!result.terminal && <button className="icon-button" title="거래 상태 새로고침" onClick={() => setRefresh(value => value + 1)}><RefreshCw /></button>}
    {result.terminal && <button className="icon-button" title="거래 상태 닫기" onClick={() => setResult(undefined)}><X /></button>}
  </section>;
}
