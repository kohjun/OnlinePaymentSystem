import { useCallback, useEffect, useMemo, useState } from 'react';
import {
  Banknote,
  Check,
  CircleAlert,
  CircleX,
  Clock3,
  Loader2,
  PackageCheck,
  RefreshCw,
  ShieldCheck,
  Truck,
  WalletCards
} from 'lucide-react';
import { api } from './api';
import { cancellationLabel } from './cancellationStatus';
import { formatMoney } from './EventCard';
import type {
  FulfillmentStatus,
  MarketplaceOrder,
  ProviderSellerStatus,
  SandboxStatus,
  SellerBusinessType,
  SellerPayout,
  SellerPayoutAccount,
  SellerPayoutAccountInput,
  SellerPayoutStatus,
  SettlementStatement
} from './types';

const KOREAN_BANKS: { code: string; name: string }[] = [
  { code: '004', name: 'KB국민은행' },
  { code: '088', name: '신한은행' },
  { code: '020', name: '우리은행' },
  { code: '081', name: '하나은행' },
  { code: '003', name: 'IBK기업은행' },
  { code: '011', name: 'NH농협은행' },
  { code: '090', name: '카카오뱅크' },
  { code: '089', name: '케이뱅크' },
  { code: '092', name: '토스뱅크' },
  { code: '071', name: '우체국' },
];

const providerSellerLabels: Record<ProviderSellerStatus, string> = {
  UNREGISTERED: 'Toss 셀러 미등록',
  APPROVAL_REQUIRED: 'Toss KYC 심사 대기',
  PARTIALLY_APPROVED: 'Toss 부분 승인',
  KYC_REQUIRED: 'Toss 추가 서류 필요',
  APPROVED: 'Toss 지급대행 승인 완료',
  REJECTED: 'Toss 심사 반려',
};

const paymentMethodLabels: Record<string, string> = {
  CREDIT_CARD: '신용·체크카드',
  DEBIT_CARD: '체크카드',
  BANK_TRANSFER: '계좌이체',
  VIRTUAL_ACCOUNT: '가상계좌',
  TOSS_PAY: '토스페이',
};

type Notify = (message: string, tone?: 'success' | 'error' | 'info') => void;

const fulfillmentLabels: Record<FulfillmentStatus, string> = {
  NOT_READY: '결제 대기',
  READY_TO_FULFILL: '발송 준비',
  PROCESSING: '포장 중',
  SHIPPED: '배송 중',
  DELIVERED: '배송 완료',
  CANCELLED: '처리 취소'
};

const payoutLabels: Record<SellerPayoutStatus, string> = {
  HELD: '구매 확정 대기',
  READY_FOR_RELEASE: '정산 예정',
  DISPUTED: '분쟁 보류',
  RELEASED: '정산 완료',
  CANCELLED: '정산 취소',
  RECOVERY_REQUIRED: '회수 필요',
  RECOVERED: '회수 완료'
};

export function SellerOrders({ sellerId, notify }: { sellerId: string; notify: Notify }) {
  const [orders, setOrders] = useState<MarketplaceOrder[]>([]);
  const [loading, setLoading] = useState(true);
  const [busyOrderId, setBusyOrderId] = useState<string>();
  const [filter, setFilter] = useState<'ALL' | 'ACTION' | 'DISPUTED'>('ACTION');
  const [shipping, setShipping] = useState<{ orderId: string; carrier: string; trackingNumber: string }>();

  const load = useCallback(async () => {
    setLoading(true);
    try { setOrders(await api.sellerOrders(sellerId)); }
    catch (error) { notify((error as Error).message, 'error'); }
    finally { setLoading(false); }
  }, [notify, sellerId]);

  useEffect(() => { void load(); }, [load]);

  const visibleOrders = useMemo(() => orders.filter(order => {
    if (filter === 'DISPUTED') return Boolean(order.disputedAt);
    if (filter === 'ACTION') return order.status === 'PAID' && !order.cancellationStatus && !order.disputedAt && (order.fulfillmentStatus === 'READY_TO_FULFILL' || order.fulfillmentStatus === 'PROCESSING');
    return true;
  }), [filter, orders]);

  async function update(orderId: string, status: 'PROCESSING' | 'SHIPPED', carrier?: string, trackingNumber?: string) {
    setBusyOrderId(orderId);
    try {
      await api.updateFulfillment(sellerId, orderId, status, carrier, trackingNumber);
      notify(status === 'PROCESSING' ? '주문 포장을 시작했습니다.' : '송장 정보를 등록했습니다.', 'success');
      setShipping(undefined);
      await load();
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setBusyOrderId(undefined); }
  }

  async function cancel(orderId: string) {
    setBusyOrderId(orderId);
    try {
      await api.cancelOrder(orderId, '판매자 배송 전 취소');
      notify('취소 요청을 접수했습니다. 주문에서 환불 상태를 확인해 주세요.', 'info');
      await load();
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setBusyOrderId(undefined); }
  }

  return <section className="seller-operations">
    <header className="seller-section-header">
      <div><h2>판매 주문</h2><span>결제 완료 주문의 포장과 배송 상태를 처리합니다.</span></div>
      <div className="seller-section-actions">
        <select value={filter} onChange={event => setFilter(event.target.value as typeof filter)} aria-label="판매 주문 필터">
          <option value="ACTION">처리 필요</option><option value="ALL">전체 주문</option><option value="DISPUTED">분쟁 주문</option>
        </select>
        <button className="icon-button" onClick={() => void load()} title="주문 새로고침"><RefreshCw /></button>
      </div>
    </header>
    {loading ? <div className="content-state"><Loader2 className="spin" />판매 주문을 불러오는 중입니다</div>
      : visibleOrders.length === 0 ? <div className="seller-empty"><PackageCheck /><strong>현재 처리할 주문이 없습니다</strong></div>
        : <div className="seller-order-list" role="table" aria-label="판매 주문 목록">
          {visibleOrders.map(order => <article key={order.marketplaceOrderId} role="row">
            <div className="seller-order-main"><span>{new Date(order.createdAt).toLocaleString('ko-KR')}</span><strong>{order.productId || order.title || order.marketplaceOrderId}</strong><small>{order.marketplaceOrderId} · 구매자 {order.customerId || '-'}</small></div>
            <div><span>결제 / 수량</span><strong>{formatMoney(order.amount)}</strong><small>{order.quantity ?? 1}개 · {order.status}</small></div>
            <div><span>배송 상태</span><strong className={`status-text status-text--${order.fulfillmentStatus.toLowerCase()}`}>{fulfillmentLabels[order.fulfillmentStatus as FulfillmentStatus] ?? order.fulfillmentStatus}</strong>{order.trackingNumber && <small>{order.trackingCarrier} {order.trackingNumber}</small>}</div>
            <div className="seller-order-address"><span>배송지</span><strong>{order.shippingRecipientName || (order.seatId ? '디지털 티켓' : '-')}</strong><small>{order.seatId || [order.shippingPostalCode, order.shippingAddress].filter(Boolean).join(' ') || '-'}</small></div>
            <div className="seller-list__actions">
              {order.cancellationStatus ? <span className="seller-order-alert"><CircleAlert />{cancellationLabel(order.cancellationStatus)}</span>
                : order.status !== 'PAID' ? <span>{order.status}</span>
                : order.disputedAt ? <span className="seller-order-alert"><CircleAlert />분쟁 처리 중</span>
                : order.fulfillmentStatus === 'READY_TO_FULFILL' ? <><button className="secondary-button" disabled={busyOrderId === order.marketplaceOrderId} onClick={() => void update(order.marketplaceOrderId, 'PROCESSING')}><PackageCheck />포장 시작</button><button className="secondary-button" disabled={busyOrderId === order.marketplaceOrderId} onClick={() => void cancel(order.marketplaceOrderId)}><CircleX />판매 취소</button></>
                  : order.fulfillmentStatus === 'PROCESSING' ? <><button className="secondary-button" onClick={() => setShipping({ orderId: order.marketplaceOrderId, carrier: '', trackingNumber: '' })}><Truck />송장 등록</button><button className="secondary-button" disabled={busyOrderId === order.marketplaceOrderId} onClick={() => void cancel(order.marketplaceOrderId)}><CircleX />판매 취소</button></>
                    : null}
            </div>
            {shipping?.orderId === order.marketplaceOrderId && <div className="shipping-editor">
              <label>택배사<input value={shipping.carrier} onChange={event => setShipping({ ...shipping, carrier: event.target.value })} placeholder="예: CJ대한통운" /></label>
              <label>송장 번호<input value={shipping.trackingNumber} onChange={event => setShipping({ ...shipping, trackingNumber: event.target.value })} /></label>
              <button className="secondary-button" onClick={() => setShipping(undefined)}>취소</button>
              <button className="primary-button" disabled={busyOrderId === order.marketplaceOrderId || !shipping.carrier.trim() || !shipping.trackingNumber.trim()} onClick={() => void update(order.marketplaceOrderId, 'SHIPPED', shipping.carrier.trim(), shipping.trackingNumber.trim())}><Truck />배송 시작</button>
            </div>}
          </article>)}
        </div>}
  </section>;
}

const emptyAccount: SellerPayoutAccountInput = {
  accountRef: '',
  accountNumber: '',
  bankCode: '088',
  bankName: '신한은행',
  accountHolderName: '',
  accountLast4: '',
  businessType: 'INDIVIDUAL',
  legalName: '',
  businessRegistrationNumber: '',
  contactEmail: '',
  contactPhone: '',
  note: ''
};

export function SellerSettlements({ sellerId, notify }: { sellerId: string; notify: Notify }) {
  const [account, setAccount] = useState<SellerPayoutAccount>();
  const [payouts, setPayouts] = useState<SellerPayout[]>([]);
  const [statements, setStatements] = useState<SettlementStatement[]>([]);
  const [sandboxStatus, setSandboxStatus] = useState<SandboxStatus>();
  const [form, setForm] = useState<SellerPayoutAccountInput>(emptyAccount);
  const [editing, setEditing] = useState(false);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);

  const load = useCallback(async () => {
    setLoading(true);
    try {
      const [nextAccount, nextPayouts, nextStatements, nextSandbox] = await Promise.all([
        api.sellerPayoutAccount(),
        api.sellerPayouts(sellerId),
        typeof api.sellerStatements === 'function' ? api.sellerStatements(sellerId).catch(() => []) : Promise.resolve([]),
        typeof api.sandboxStatus === 'function' ? api.sandboxStatus() : Promise.resolve({ enabled: false }),
      ]);
      setAccount(nextAccount);
      setPayouts(nextPayouts);
      setStatements(nextStatements);
      setSandboxStatus(nextSandbox);
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setLoading(false); }
  }, [notify, sellerId]);

  useEffect(() => { void load(); }, [load]);

  const totals = useMemo(() => payouts.reduce((sum, payout) => {
    if (payout.status === 'RELEASED') sum.released += Number(payout.netAmount);
    else if (payout.status === 'READY_FOR_RELEASE') sum.ready += Number(payout.netAmount);
    else if (payout.status === 'HELD') sum.held += Number(payout.netAmount);
    return sum;
  }, { held: 0, ready: 0, released: 0 }), [payouts]);

  function openAccountForm() {
    setForm(account ? {
      accountRef: account.accountRef,
      accountNumber: '',
      bankCode: account.bankCode,
      bankName: account.bankName,
      accountHolderName: account.accountHolderName,
      accountLast4: account.accountLast4,
      businessType: account.businessType ?? 'INDIVIDUAL',
      legalName: account.legalName ?? account.accountHolderName,
      businessRegistrationNumber: account.businessRegistrationNumber ?? '',
      contactEmail: account.contactEmail ?? '',
      contactPhone: account.contactPhone ?? '',
      note: ''
    } : { ...emptyAccount });
    setEditing(true);
  }

  async function submitAccount() {
    setBusy(true);
    try {
      const updated = await api.submitSellerPayoutAccount(form);
      setAccount(updated);
      setEditing(false);
      notify('정산 계좌와 사업자 정보를 검수 요청했습니다.', 'success');
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setBusy(false); }
  }

  async function syncKyc() {
    if (typeof api.syncSellerPayoutAccount !== 'function') return;
    setBusy(true);
    try {
      const updated = await api.syncSellerPayoutAccount();
      setAccount(updated);
      notify('Toss 지급대행 셀러 KYC 상태를 동기화했습니다.', 'info');
    } catch (error) {
      notify((error as Error).message, 'error');
      // 아직 등록되지 않은 계좌는 계좌번호를 다시 입력해야 하므로 입력 화면을 바로 연다.
      if (!account?.providerSellerId) openAccountForm();
    }
    finally { setBusy(false); }
  }

  async function requestRelease(payoutId: string) {
    if (typeof api.releaseSellerPayout !== 'function') return;
    setBusy(true);
    try {
      await api.releaseSellerPayout(sellerId, payoutId);
      notify('정산 지급 요청이 전송되었습니다.', 'success');
      await load();
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setBusy(false); }
  }

  async function createStatement() {
    if (typeof api.generateSellerStatement !== 'function') return;
    setBusy(true);
    try {
      await api.generateSellerStatement(sellerId);
      notify('정산 명세서가 발행되었습니다.', 'success');
      await load();
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setBusy(false); }
  }

  if (loading) return <div className="content-state"><Loader2 className="spin" />정산 정보를 불러오는 중입니다</div>;
  const accountEditable = !account || account.status === 'REJECTED';
  const digits = (form.accountNumber ?? '').replace(/\D/g, '');
  const legacyValid = Boolean(form.accountRef?.trim() && /^\d{4}$/.test(form.accountLast4 ?? ''));
  const structuredValid = digits.length >= 6;
  const businessValid = form.businessType === 'INDIVIDUAL'
    || ((form.businessRegistrationNumber ?? '').replace(/\D/g, '').length >= 10);
  const accountValid = Boolean(form.bankCode.trim() && form.bankName.trim() && form.accountHolderName.trim() && businessValid && (structuredValid || legacyValid));

  return <section className="seller-operations">
    <header className="seller-section-header">
      <div><h2>정산 관리</h2><span>판매 대금, 수수료(PG·플랫폼·부가세), Toss KYC 및 송금 상태를 관리합니다.</span></div>
      <div className="seller-section-actions">
        {typeof api.generateSellerStatement === 'function' && (
          <button className="secondary-button" disabled={busy} onClick={() => void createStatement()}>정산 명세서 발행</button>
        )}
        <button className="icon-button" onClick={() => void load()} title="정산 새로고침"><RefreshCw /></button>
      </div>
    </header>
    <div className="settlement-summary">
      <div><Clock3 /><span>구매 확정 대기</span><strong>{formatMoney(totals.held)}</strong></div>
      <div><Banknote /><span>정산 예정</span><strong>{formatMoney(totals.ready)}</strong></div>
      <div><Check /><span>정산 완료</span><strong>{formatMoney(totals.released)}</strong></div>
    </div>
    <section className={`payout-account payout-account--${account?.status?.toLowerCase() ?? 'empty'}`}>
      <WalletCards />
      <div>
        <strong>{account ? `${account.bankName} · ${account.accountHolderName}` : '정산 계좌 미등록'}</strong>
        <span>{account ? `계좌 끝자리 ****${account.accountLast4}${account.providerSellerId ? ` · Toss 셀러 ${account.providerSellerId}` : ''}` : '판매 대금 수령 계좌와 정산 정보를 등록해 주세요.'}</span>
        {account?.providerSellerStatus && (
          <small className="payout-account__kyc">{providerSellerLabels[account.providerSellerStatus] ?? account.providerSellerStatus}</small>
        )}
      </div>
      <div className="payout-account__status"><ShieldCheck /><strong>{account?.status === 'VERIFIED' ? '검증 완료' : account?.status === 'PENDING_REVIEW' ? '검수 중' : account?.status === 'REJECTED' ? '보완 필요' : '등록 필요'}</strong>{account?.reviewNote && <span>{account.reviewNote}</span>}</div>
      <div className="seller-section-actions">
        {account?.status === 'VERIFIED' && typeof api.syncSellerPayoutAccount === 'function' && (
          <button className="secondary-button" disabled={busy} onClick={() => void syncKyc()}>KYC 동기화</button>
        )}
        {sandboxStatus?.enabled && account?.providerSellerId && account.providerSellerStatus !== 'APPROVED' && (
          <button
            className="secondary-button"
            disabled={busy}
            onClick={() => void (async () => {
              setBusy(true);
              try {
                await api.sandboxApproveSellerKyc(sellerId);
                notify('샌드박스 Toss 셀러 KYC 승인을 반영했습니다.', 'success');
                await load();
              } catch (error) { notify((error as Error).message, 'error'); }
              finally { setBusy(false); }
            })()}
          >샌드박스 KYC 승인</button>
        )}
        {accountEditable && <button className="secondary-button" onClick={openAccountForm}><WalletCards />{account ? '계좌 보완' : '계좌 등록'}</button>}
      </div>
    </section>
    {editing && <section className="payout-account-form">
      <label>사업자 유형
        <select
          value={form.businessType ?? 'INDIVIDUAL'}
          onChange={event => setForm({ ...form, businessType: event.target.value as SellerBusinessType })}
        >
          <option value="INDIVIDUAL">개인 (비사업자)</option>
          <option value="INDIVIDUAL_BUSINESS">개인사업자</option>
          <option value="CORPORATE">법인사업자</option>
        </select>
      </label>
      <label>정산 은행
        <select
          value={KOREAN_BANKS.some(bank => bank.code === form.bankCode) ? form.bankCode : 'CUSTOM'}
          onChange={event => {
            const picked = KOREAN_BANKS.find(bank => bank.code === event.target.value);
            if (picked) {
              setForm({ ...form, bankCode: picked.code, bankName: picked.name });
            }
          }}
        >
          {KOREAN_BANKS.map(bank => <option key={bank.code} value={bank.code}>{bank.name} ({bank.code})</option>)}
          <option value="CUSTOM">직접 입력</option>
        </select>
      </label>
      <label>은행 코드<input maxLength={50} value={form.bankCode} onChange={event => setForm({ ...form, bankCode: event.target.value })} /></label>
      <label>은행명<input maxLength={100} value={form.bankName} onChange={event => setForm({ ...form, bankName: event.target.value })} /></label>
      <label>계좌번호<input inputMode="numeric" maxLength={40} value={form.accountNumber ?? ''} placeholder="- 없이 숫자만 입력" onChange={event => {
        const nextDigits = event.target.value.replace(/\D/g, '');
        setForm({
          ...form,
          accountNumber: nextDigits,
          accountLast4: nextDigits.length >= 4 ? nextDigits.slice(-4) : (form.accountLast4 ?? '')
        });
      }} /></label>
      <label>예금주<input maxLength={100} value={form.accountHolderName} onChange={event => setForm({ ...form, accountHolderName: event.target.value })} /></label>
      <label>대표자 · 실명<input maxLength={200} value={form.legalName ?? ''} onChange={event => setForm({ ...form, legalName: event.target.value })} /></label>
      {form.businessType !== 'INDIVIDUAL' && (
        <label>사업자등록번호<input inputMode="numeric" maxLength={30} value={form.businessRegistrationNumber ?? ''} placeholder="10자리 숫자" onChange={event => setForm({ ...form, businessRegistrationNumber: event.target.value })} /></label>
      )}
      <label>정산 안내 이메일<input type="email" maxLength={255} value={form.contactEmail ?? ''} onChange={event => setForm({ ...form, contactEmail: event.target.value })} /></label>
      <label>연락처<input maxLength={40} value={form.contactPhone ?? ''} onChange={event => setForm({ ...form, contactPhone: event.target.value })} /></label>
      <label>계좌 끝 4자리<input inputMode="numeric" maxLength={4} value={form.accountLast4 ?? ''} onChange={event => setForm({ ...form, accountLast4: event.target.value.replace(/\D/g, '').slice(0, 4) })} /></label>
      <label className="span-2">계좌 참조값<input maxLength={500} value={form.accountRef ?? ''} onChange={event => setForm({ ...form, accountRef: event.target.value })} placeholder="계좌번호 입력 시 자동 토큰화됩니다" /></label>
      <label className="span-2">검수 메모<input maxLength={1000} value={form.note} onChange={event => setForm({ ...form, note: event.target.value })} /></label>
      <footer><button className="secondary-button" onClick={() => setEditing(false)}>취소</button><button className="primary-button" disabled={busy || !accountValid} onClick={() => void submitAccount()}><ShieldCheck />계좌 검수 요청</button></footer>
    </section>}
    <div className="seller-list-heading"><div><h2>정산 내역</h2><span>판매 대금, 수수료(PG·플랫폼·부가세) 및 송금 추적</span></div></div>
    {payouts.length === 0 ? <div className="seller-empty"><Banknote /><strong>정산 내역이 없습니다</strong></div>
      : <div className="payout-list" role="region" aria-label="판매자 정산 내역">
        {payouts.map(payout => <article key={payout.payoutId}>
          <div>
            <span>{new Date(payout.createdAt).toLocaleDateString('ko-KR')}{payout.paymentMethod ? ` · ${paymentMethodLabels[payout.paymentMethod] ?? payout.paymentMethod}` : ''}</span>
            <strong>{payout.sourceId}</strong>
            <small>{payout.payoutId}{payout.scheduledPayoutDate ? ` · 예정 ${payout.scheduledPayoutDate}` : ''}</small>
          </div>
          <div><span>판매 금액</span><strong>{formatMoney(payout.grossAmount)}</strong></div>
          <div className="payout-fee-breakdown">
            <span>수수료 · 부가세</span>
            <strong>-{formatMoney(Number(payout.pgFee ?? 0) + Number(payout.platformFee) + Number(payout.feeVat ?? 0))}</strong>
            <small>PG {formatMoney(Number(payout.pgFee ?? 0))} · 플랫폼 {formatMoney(payout.platformFee)} · VAT {formatMoney(Number(payout.feeVat ?? 0))}</small>
          </div>
          <div><span>실정산 금액</span><strong>{formatMoney(payout.netAmount)}</strong></div>
          <div>
            <span>상태 · 송금 추적</span>
            <strong className={`status-text status-text--${payout.status.toLowerCase()}`}>{payoutLabels[payout.status]}</strong>
            {payout.transferStatus && (
              <small>송금: {payout.transferStatus === 'PROCESSING' ? '은행 이체 진행 중' : payout.transferStatus === 'SUCCEEDED' ? '은행 입금 완료' : payout.transferStatus === 'FAILED' ? '송금이 거절되어 운영자가 확인하고 있습니다' : payout.transferStatus === 'UNKNOWN' ? '송금 결과를 확인하고 있습니다' : payout.transferStatus}{payout.providerTransferId ? ` (${payout.providerTransferId})` : ''}</small>
            )}
            {payout.releasedAt && <small>{new Date(payout.releasedAt).toLocaleString('ko-KR')}</small>}
            <div className="payout-row-actions">
              {payout.status === 'READY_FOR_RELEASE' && account?.status === 'VERIFIED' && !payout.transferStatus && (
                <button type="button" className="secondary-button" disabled={busy} onClick={() => void requestRelease(payout.payoutId)}>정산 지급 요청</button>
              )}
              {sandboxStatus?.enabled && payout.transferStatus === 'PROCESSING' && (
                <>
                  <button type="button" className="secondary-button" disabled={busy} onClick={() => void (async () => {
                    setBusy(true);
                    try {
                      await api.sandboxSettlePayout(payout.payoutId, 'COMPLETED');
                      notify('샌드박스 은행 입금 완료(payout.changed)를 반영했습니다.', 'success');
                      await load();
                    } catch (error) { notify((error as Error).message, 'error'); }
                    finally { setBusy(false); }
                  })()}>입금완료 시뮬</button>
                  <button type="button" className="secondary-button" disabled={busy} onClick={() => void (async () => {
                    setBusy(true);
                    try {
                      await api.sandboxSettlePayout(payout.payoutId, 'FAILED');
                      notify('샌드박스 송금 실패(payout.changed)를 반영했습니다.', 'info');
                      await load();
                    } catch (error) { notify((error as Error).message, 'error'); }
                    finally { setBusy(false); }
                  })()}>실패 테스트</button>
                </>
              )}
            </div>
          </div>
        </article>)}
      </div>}
    {statements.length > 0 && (
      <>
        <div className="seller-list-heading"><div><h2>정산 명세서</h2><span>기간별 확정 정산 합계</span></div></div>
        <div className="statements-list">
          {statements.map(statement => (
            <article key={statement.statementId}>
              <div><span>{statement.periodStart} ~ {statement.periodEnd}</span><strong>{statement.statementId}</strong><small>정산 {statement.payoutCount}건</small></div>
              <div><span>총 매출</span><strong>{formatMoney(statement.grossAmount)}</strong></div>
              <div><span>총 공제액</span><strong>-{formatMoney(Number(statement.pgFeeAmount) + Number(statement.platformFeeAmount) + Number(statement.feeVatAmount))}</strong></div>
              <div><span>실지급액</span><strong>{formatMoney(statement.netAmount)}</strong><small>{statement.status}</small></div>
            </article>
          ))}
        </div>
      </>
    )}
  </section>;
}
