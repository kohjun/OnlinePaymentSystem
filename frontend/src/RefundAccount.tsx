import { useState } from 'react';
import { Check, ChevronLeft } from 'lucide-react';
import { KOREAN_BANKS } from './banks';
import { ApiError, api } from './api';
import type { RefundAccount } from './types';

export const EMPTY_REFUND_ACCOUNT: RefundAccount = { bankCode: '', accountNumber: '', holderName: '' };

/** 서버와 같은 규칙으로 먼저 걸러, 결제창을 열기 전에 알려 준다. */
export function refundAccountError(account: RefundAccount): string | undefined {
  if (!account.bankCode) return '환불받을 은행을 선택해 주세요.';
  if (!/^\d{6,20}$/.test(account.accountNumber)) return '환불받을 계좌번호를 숫자 6~20자리로 입력해 주세요.';
  if (!account.holderName.trim()) return '환불받을 계좌의 예금주명을 입력해 주세요.';
  return undefined;
}

export function RefundAccountFields({ value, onChange, disabled }: {
  value: RefundAccount;
  onChange: (next: RefundAccount) => void;
  disabled?: boolean;
}) {
  return <fieldset className="refund-account" disabled={disabled}>
    <legend>환불받을 계좌</legend>
    <p>입금한 뒤 주문을 취소하면 이 계좌로 돌려드립니다. 본인 명의 계좌를 입력해 주세요.</p>
    <label>은행<select value={value.bankCode} onChange={event => onChange({ ...value, bankCode: event.target.value })}>
      <option value="">은행 선택</option>
      {KOREAN_BANKS.map(bank => <option key={bank.code} value={bank.code}>{bank.name}</option>)}
    </select></label>
    <label>계좌번호<input inputMode="numeric" autoComplete="off" maxLength={30} placeholder="- 없이 숫자만 입력" value={value.accountNumber}
      onChange={event => onChange({ ...value, accountNumber: event.target.value.replace(/\D/g, '') })} /></label>
    <label>예금주<input autoComplete="off" maxLength={60} value={value.holderName}
      onChange={event => onChange({ ...value, holderName: event.target.value })} /></label>
  </fieldset>;
}

/** 등록한 계좌로 환불하지 못했을 때 계좌를 고쳐 환불을 이어 가는 화면. */
export function RefundAccountCorrection({ orderId, close, notify }: {
  orderId: string;
  close: () => void;
  notify: (message: string, tone?: 'success' | 'error' | 'info') => void;
}) {
  const [account, setAccount] = useState<RefundAccount>(EMPTY_REFUND_ACCOUNT);
  const [busy, setBusy] = useState(false);

  async function submit() {
    const problem = refundAccountError(account);
    if (problem) return notify(problem, 'error');
    setBusy(true);
    try {
      await api.updateRefundAccount(orderId, account);
      notify('환불 계좌를 저장했습니다. 환불을 이어서 진행합니다.', 'success');
      close();
    } catch (error) {
      const failure = error as ApiError;
      notify(`${failure.message}${failure.correlationId ? ` · 문의 코드 ${failure.correlationId}` : ''}`, 'error');
    } finally {
      setBusy(false);
    }
  }

  return <section className="address-view" aria-labelledby="refund-account-title">
    <header>
      <button className="icon-button" type="button" onClick={close} title="마켓으로"><ChevronLeft /></button>
      <div><h1 id="refund-account-title">환불 계좌 입력</h1><p>주문 {orderId}의 환불을 이어서 진행합니다.</p></div>
    </header>
    <form className="refund-account-form" onSubmit={event => { event.preventDefault(); void submit(); }}>
      <RefundAccountFields value={account} onChange={setAccount} disabled={busy} />
      <button className="primary-button" type="submit" disabled={busy}><Check />계좌 저장하고 환불받기</button>
    </form>
  </section>;
}
