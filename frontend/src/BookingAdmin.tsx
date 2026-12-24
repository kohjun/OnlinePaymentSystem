import { useEffect, useState } from 'react';
import { Building2, CalendarCheck, CalendarX, CheckCircle2, ChevronLeft, Copy, KeyRound, Loader2, Plus, RefreshCw, Store, X } from 'lucide-react';
import { ApiError, api } from './api';
import { BookingCatalog } from './BookingCatalog';
import { Dialog, PagedList, localTime, usePages, type Notify, type PanelProps } from './bookingAdminParts';
import { formatMoney } from './EventCard';
import { Merchants } from './Merchants';
import { formatPeriod, formatTime } from './pay/slotTime';
import type { AdminBooking, AdminSlot, ApiKey, ApiKeyKind, BookingCancellationStatus, BookingStatus, CancelledBooking } from './types';


type View = 'BOOKINGS' | 'CANCELLATIONS' | 'CATALOG' | 'KEYS' | 'MERCHANTS';
const tabs = [
  { view: 'BOOKINGS', label: '예약 목록', icon: CalendarCheck },
  { view: 'CANCELLATIONS', label: '취소 요청', icon: CalendarX },
  { view: 'CATALOG', label: '상품과 시간', icon: Store },
  { view: 'KEYS', label: 'API 키', icon: KeyRound },
  { view: 'MERCHANTS', label: '사업자', icon: Building2 }
] as const;

/**
 * @param waiting 승인을 기다리는 취소 요청 수. 아직 모르면 없다
 * @param operator 이 서버를 운영하는 관리자. 다른 사업자를 등록할 수 있다
 * @param close 없으면 돌아갈 화면이 없다
 */
export function BookingAdmin({ waiting, operator = false, refreshWaiting, close, notify }: {
  waiting?: number;
  operator?: boolean;
  refreshWaiting: () => void;
  close?: () => void;
  notify: Notify;
}) {
  // 처리할 취소 요청이 있으면 그것부터 보여준다.
  const [view, setView] = useState<View>(waiting ? 'CANCELLATIONS' : 'BOOKINGS');
  /** 예약 목록을 이 시간의 예약만으로 좁힌다. */
  const [slot, setSlot] = useState<AdminSlot>();
  const [version, setVersion] = useState(0);

  function refresh() {
    setVersion(value => value + 1);
    refreshWaiting();
  }

  return <section className="admin-view">
    <header className="admin-view__header">
      {close && <button className="icon-button" onClick={close} title="마켓으로"><ChevronLeft /></button>}
      <div><h1>예약 관리</h1><p>예약 API로 받는 예약과 취소 요청, 판매할 시간과 API 키를 관리합니다.</p></div>
      <button className="icon-button" onClick={refresh} title="새로고침"><RefreshCw /></button>
    </header>
    <nav className="seller-tabs admin-tabs" aria-label="예약 관리 메뉴">
      {tabs.filter(tab => operator || tab.view !== 'MERCHANTS').map(({ view: value, label, icon: Icon }) => <button key={value} aria-current={view === value ? 'page' : undefined}
        onClick={() => { setView(value); setSlot(undefined); }}><Icon />{label}{value === 'CANCELLATIONS' && Boolean(waiting) && ` ${waiting}`}</button>)}
    </nav>
    {view === 'BOOKINGS' && <Bookings version={version} slot={slot} showAll={() => setSlot(undefined)} notify={notify} />}
    {view === 'CANCELLATIONS' && <Cancellations version={version} waiting={waiting} notify={notify} onDecided={refresh} />}
    {view === 'CATALOG' && <BookingCatalog version={version} notify={notify} showBookings={chosen => { setSlot(chosen); setView('BOOKINGS'); }} />}
    {view === 'KEYS' && <ApiKeys version={version} notify={notify} />}
    {view === 'MERCHANTS' && <Merchants version={version} notify={notify} />}
  </section>;
}

const bookingFilters: Array<{ value?: BookingStatus; label: string }> = [
  { value: 'CONFIRMED', label: '예약 확정' },
  { value: 'AWAITING_PAYMENT', label: '결제 대기' },
  { value: 'PAYMENT_PROCESSING', label: '결제 확인 중' },
  { value: 'HELD', label: '선점 중' },
  { value: 'CANCELLED', label: '취소됨' },
  { value: 'PAYMENT_FAILED', label: '결제 실패' },
  { value: 'EXPIRED', label: '기한 지남' },
  { value: 'RELEASED', label: '선점 해제' },
  { label: '전체' }
];

/** @param slot 있으면 이 시간의 예약만 보여준다 */
function Bookings({ version, slot, showAll, notify }: PanelProps & { slot?: AdminSlot; showAll: () => void }) {
  const [status, setStatus] = useState<BookingStatus | undefined>('CONFIRMED');
  const pages = usePages(`${status} ${slot?.slotId}`, version,
    cursor => api.adminBookings({ status, slotId: slot?.slotId, cursor }), notify);

  return <>
    <div className="booking-toolbar">
      {slot && <div className="booking-slot-filter">
        <div><strong>{slot.title}</strong><span>{formatPeriod(slot.startsAt, slot.endsAt)}</span></div>
        <button className="secondary-button" onClick={showAll}><X />모든 시간 보기</button>
      </div>}
      <div className="chip-group" role="group" aria-label="예약 상태">
        {bookingFilters.map(item => <button key={item.label} type="button" aria-pressed={status === item.value}
          onClick={() => setStatus(item.value)}>{item.label}</button>)}
      </div>
      <p>최근에 들어온 예약부터 보여줍니다.</p>
    </div>
    <PagedList name="예약을" pages={pages} empty={<><CalendarCheck /><strong>해당하는 예약이 없습니다</strong></>}>
      {booking => <BookingItem key={booking.bookingId} booking={booking} />}
    </PagedList>
  </>;
}

function BookingItem({ booking }: { booking: AdminBooking }) {
  const { slot, customer, cancellation } = booking;
  const cancellationLabel = cancellation && cancellationFilters.find(item => item.value === cancellation.status)!.label;
  return <article>
    <header>
      <div><strong>{slot.title}</strong><small>{formatPeriod(slot.startsAt, slot.endsAt)} · {booking.quantity}명</small></div>
      <div><span>{bookingFilters.find(item => item.value === booking.status)!.label}</span><strong>{formatMoney(booking.totalPrice.amount)}</strong></div>
    </header>
    <dl>
      <div><dt>고객</dt><dd>{customer.name ? `${customer.name} · ${customer.phone}` : '연락처를 아직 받지 않음'}</dd></div>
      <div><dt>예약이 들어온 시각</dt><dd>{formatTime(booking.createdAt)}</dd></div>
      {booking.expiresAt && <div><dt>결제 기한</dt><dd>{formatTime(booking.expiresAt)}</dd></div>}
      <div><dt>예약 번호</dt><dd>{booking.bookingId}</dd></div>
      <div><dt>고객 구분값</dt><dd>{customer.reference}</dd></div>
      {cancellationLabel && <div><dt>취소 요청</dt><dd>{cancellationLabel}</dd></div>}
    </dl>
  </article>;
}

const cancellationFilters: Array<{ value: BookingCancellationStatus; label: string; hint: string; empty: string }> = [
  { value: 'AWAITING_APPROVAL', label: '승인 대기', hint: '승인하면 바로 환불을 시작합니다. 결정하기 전까지 예약은 그대로 유효합니다.', empty: '승인을 기다리는 취소 요청이 없습니다' },
  { value: 'PROCESSING', label: '환불 처리 중', hint: '환불 결과를 자동으로 다시 확인합니다. 오래 남아 있으면 결제사 화면에서 확인하고, 환불되지 않았으면 거기서 환불해 주세요.', empty: '처리 중인 환불이 없습니다' },
  { value: 'FAILED', label: '환불 실패', hint: '결제사가 환불을 거절했고 예약은 그대로 유효합니다. 결제사 화면에서 전액 환불하면 여기에도 취소로 반영됩니다.', empty: '실패한 환불이 없습니다' },
  { value: 'REJECTED', label: '거절함', hint: '취소를 거절했고 예약은 그대로 유효합니다. 다시 요청하면 승인 대기로 돌아갑니다.', empty: '거절한 요청이 없습니다' },
  { value: 'COMPLETED', label: '취소 완료', hint: '환불이 끝났고 자리는 다시 예약할 수 있습니다.', empty: '취소된 예약이 없습니다' }
];

function Cancellations({ version, waiting, notify, onDecided }: PanelProps & { waiting?: number; onDecided: () => void }) {
  const [status, setStatus] = useState<BookingCancellationStatus>('AWAITING_APPROVAL');
  const [decision, setDecision] = useState<{ booking: CancelledBooking; approve: boolean }>();
  const filter = cancellationFilters.find(item => item.value === status)!;

  const pages = usePages(status, `${version} ${waiting}`,
    cursor => api.cancelledBookings(status, cursor), notify);

  return <>
    <div className="booking-toolbar">
      <div className="chip-group" role="group" aria-label="취소 상태">
        {cancellationFilters.map(item => <button key={item.value} type="button" aria-pressed={status === item.value}
          onClick={() => setStatus(item.value)}>{item.label}</button>)}
      </div>
      <p>{filter.hint}</p>
    </div>
    <PagedList name="취소 요청을" pages={pages} empty={<><CheckCircle2 /><strong>{filter.empty}</strong></>}>
      {booking => <CancellationItem key={booking.bookingId} booking={booking} decide={approve => setDecision({ booking, approve })} />}
    </PagedList>
    {decision && <DecisionDialog {...decision} notify={notify} close={() => setDecision(undefined)}
      onDecided={() => { setDecision(undefined); onDecided(); }} />}
  </>;
}

function CancellationItem({ booking, decide }: { booking: CancelledBooking; decide: (approve: boolean) => void }) {
  const { slot, customer, cancellation } = booking;
  return <article>
    <header>
      <div><strong>{slot.title}</strong><small>{formatPeriod(slot.startsAt, slot.endsAt)} · {booking.quantity}명</small></div>
      <div><span>{cancellation.status === 'COMPLETED' ? '환불한 금액' : '환불할 금액'}</span><strong>{formatMoney(cancellation.refund.amount)}</strong></div>
    </header>
    <dl>
      <div><dt>고객</dt><dd>{customer.name ?? '-'} · {customer.phone ?? '-'}</dd></div>
      <div><dt>요청한 시각</dt><dd>{formatTime(cancellation.requestedAt)}</dd></div>
      <div><dt>예약 번호</dt><dd>{booking.bookingId}</dd></div>
      <div><dt>고객 구분값</dt><dd>{customer.reference}</dd></div>
      <div className="booking-list__text"><dt>요청 사유</dt><dd>{cancellation.reason ?? '적지 않음'}</dd></div>
      {cancellation.rejectionReason && <div className="booking-list__text"><dt>거절 사유</dt><dd>{cancellation.rejectionReason}</dd></div>}
    </dl>
    {cancellation.status === 'AWAITING_APPROVAL' && <footer>
      <button className="admin-action admin-action--danger" onClick={() => decide(false)}>거절</button>
      <button className="admin-action admin-action--success" onClick={() => decide(true)}>승인</button>
    </footer>}
  </article>;
}

function DecisionDialog({ booking, approve, notify, close, onDecided }: {
  booking: CancelledBooking;
  approve: boolean;
  notify: Notify;
  close: () => void;
  onDecided: () => void;
}) {
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState(false);
  const refund = booking.cancellation.refund.amount;

  async function submit() {
    setBusy(true);
    try {
      const { cancellation } = approve
        ? await api.approveBookingCancellation(booking.bookingId)
        : await api.rejectBookingCancellation(booking.bookingId, reason.trim());
      if (cancellation.status === 'COMPLETED') {
        notify(cancellation.refund.amount ? `${formatMoney(cancellation.refund.amount)}을 환불하고 예약을 취소했습니다.` : '예약을 취소했습니다.', 'success');
      } else if (cancellation.status === 'PROCESSING') {
        notify('환불을 시작했습니다. 결제사의 결과를 확인하면 예약이 취소됩니다.', 'info');
      } else if (cancellation.status === 'FAILED') {
        notify('결제사가 환불을 거절했습니다. 예약은 그대로 유효합니다.', 'error');
      } else {
        notify('취소 요청을 거절했습니다. 예약은 그대로 유효합니다.', 'success');
      }
      onDecided();
    } catch (error) {
      notify((error as Error).message, 'error');
      // 그사이 다른 사람이 결정했다. 목록을 새로 읽어 지금 상태를 보여준다.
      if (error instanceof ApiError && error.status === 409) onDecided();
      else setBusy(false);
    }
  }

  return <Dialog title={approve ? '취소 승인' : '취소 거절'} about={`${booking.slot.title} · ${booking.customer.name ?? booking.customer.reference}`}
    busy={busy} close={close} submit={() => void submit()}>
    {approve
      ? <p>{refund
        ? <><strong>{formatMoney(refund)}</strong>을 결제사에 환불 요청합니다. 시작한 환불은 되돌릴 수 없습니다.</>
        : '돌려줄 금액이 없습니다. 예약을 취소하고 자리를 다시 엽니다.'}</p>
      : <label>거절 사유 (필수)<textarea autoFocus required maxLength={200} value={reason} onChange={event => setReason(event.target.value)} />
        <small>예약을 만든 에이전트와 서버에도 그대로 보입니다. 개인정보는 적지 마세요.</small></label>}
    <footer>
      <button type="button" className="secondary-button" disabled={busy} onClick={close}>닫기</button>
      <button type="submit" className={`admin-action admin-action--${approve ? 'success' : 'danger'}`} disabled={busy || (!approve && !reason.trim())}>
        {busy && <Loader2 className="spin" />}{!approve ? '거절 확정' : refund ? '승인하고 환불' : '승인하고 취소'}</button>
    </footer>
  </Dialog>;
}

const scopes: Array<{ value: string; label: string; serverOnly?: boolean }> = [
  { value: 'slots:read', label: '시간과 가격 조회' },
  { value: 'bookings:read', label: '예약 조회' },
  { value: 'bookings:write', label: '예약, 결제 링크, 해제' },
  { value: 'cancellations:request', label: '취소 요청' },
  { value: 'catalog:write', label: '상품과 시간 등록', serverOnly: true },
  { value: 'cancellations:approve', label: '취소 승인. 이 키로 취소를 요청하면 승인 없이 바로 환불됩니다', serverOnly: true }
];
const kindLabels: Record<ApiKeyKind, string> = { AGENT: 'AI 에이전트', SERVER: '사업자 서버' };

/** 확인 없이 환불할 수 있는 권한은 직접 골라야만 준다. */
const defaultScopes = (kind: ApiKeyKind) => scopes
  .filter(scope => kind === 'SERVER' ? scope.value !== 'cancellations:approve' : !scope.serverOnly)
  .map(scope => scope.value);

function keyState(key: ApiKey): 'ACTIVE' | 'EXPIRED' | 'REVOKED' {
  if (key.revokedAt) return 'REVOKED';
  return key.expiresAt && new Date(key.expiresAt) <= new Date() ? 'EXPIRED' : 'ACTIVE';
}
const keyStateLabels = { ACTIVE: '사용 중', EXPIRED: '만료됨', REVOKED: '폐기됨' };

function ApiKeys({ version, notify }: PanelProps) {
  const [keys, setKeys] = useState<ApiKey[]>();
  const [failed, setFailed] = useState(false);
  const [changes, setChanges] = useState(0);
  const [issuing, setIssuing] = useState(false);
  const [revoking, setRevoking] = useState<ApiKey>();

  useEffect(() => {
    let stale = false;
    setFailed(false);
    api.apiKeys()
      .then(next => { if (!stale) setKeys(next); })
      .catch(error => { if (!stale) { setFailed(true); notify((error as Error).message, 'error'); } });
    return () => { stale = true; };
  }, [version, changes, notify]);

  const changed = () => setChanges(value => value + 1);

  return <>
    <header className="seller-section-header booking-key-header">
      <div><h2>API 키</h2><span>키를 받은 쪽은 키에 준 권한만 쓸 수 있습니다.</span></div>
      <button className="secondary-button" onClick={() => setIssuing(true)}><Plus />새 키 발급</button>
    </header>
    {!keys ? (failed
      ? <div className="admin-empty"><strong>API 키를 불러오지 못했습니다</strong></div>
      : <div className="content-state"><Loader2 className="spin" />API 키를 불러오는 중입니다</div>)
      : keys.length === 0 ? <div className="admin-empty"><KeyRound /><strong>발급한 키가 없습니다</strong></div>
        : <div className="admin-item-list booking-list">{keys.map(key => {
          const state = keyState(key);
          return <article key={key.apiKeyId} className={state === 'ACTIVE' ? undefined : 'booking-list__inactive'}>
            <header>
              <div><strong>{key.name}</strong><small>{kindLabels[key.kind]} · 끝자리 {key.hint}</small></div>
              <div><strong>{keyStateLabels[state]}</strong></div>
            </header>
            <dl>
              <div><dt>발급</dt><dd>{localTime(key.createdAt)}</dd></div>
              <div><dt>{key.revokedAt ? '폐기' : '만료'}</dt><dd>{key.revokedAt ? localTime(key.revokedAt) : key.expiresAt ? localTime(key.expiresAt) : '없음'}</dd></div>
              <div className="booking-list__text"><dt>권한</dt><dd>{scopes.filter(scope => key.scopes.includes(scope.value)).map(scope => scope.label.split('.')[0]).join(' · ')}</dd></div>
            </dl>
            {state === 'ACTIVE' && <footer><button className="admin-action admin-action--danger" onClick={() => setRevoking(key)}>폐기</button></footer>}
          </article>;
        })}</div>}
    {issuing && <IssueDialog notify={notify} onIssued={changed} close={() => setIssuing(false)} />}
    {revoking && <RevokeDialog apiKey={revoking} notify={notify} onRevoked={changed} close={() => setRevoking(undefined)} />}
  </>;
}

function IssueDialog({ notify, onIssued, close }: { notify: Notify; onIssued: () => void; close: () => void }) {
  const [name, setName] = useState('');
  const [kind, setKind] = useState<ApiKeyKind>('AGENT');
  const [selected, setSelected] = useState(() => defaultScopes('AGENT'));
  const [lastDay, setLastDay] = useState('');
  const [busy, setBusy] = useState(false);
  /** 키 원문. 이 화면에만 있고 닫으면 사라진다. */
  const [secret, setSecret] = useState<string>();

  async function submit() {
    setBusy(true);
    try {
      const issued = await api.issueApiKey({
        name: name.trim(), kind, scopes: selected,
        expiresAt: lastDay ? new Date(`${lastDay}T23:59:59`).toISOString() : undefined
      });
      setSecret(issued.key);
      onIssued();
    } catch (error) { notify((error as Error).message, 'error'); }
    finally { setBusy(false); }
  }

  async function copy() {
    try {
      await navigator.clipboard.writeText(secret!);
      notify('키를 복사했습니다.', 'success');
    } catch { notify('복사하지 못했습니다. 키를 직접 선택해 복사해 주세요.', 'error'); }
  }

  // 키를 옮겨 적기 전에 실수로 닫지 않도록 바깥을 눌러도 닫지 않는다.
  if (secret) return <Dialog title="키를 발급했습니다" about={`${name.trim()} · ${kindLabels[kind]}`} submit={close}>
    <p><strong>이 키는 지금 한 번만 볼 수 있습니다.</strong> 안전한 곳에 옮겨 둔 뒤 닫아 주세요. 잃어버리면 폐기하고 새로 발급해야 합니다.</p>
    <label>API 키<input className="issued-key" readOnly autoFocus value={secret} onFocus={event => event.target.select()} /></label>
    <footer>
      <button type="button" className="secondary-button" onClick={() => void copy()}><Copy />복사</button>
      <button type="submit" className="admin-action admin-action--success">옮겨 두었습니다</button>
    </footer>
  </Dialog>;

  return <Dialog title="새 API 키 발급" busy={busy} close={close} submit={() => void submit()}>
    <label>이름<input autoFocus required maxLength={100} placeholder="예: 상담 에이전트" value={name} onChange={event => setName(event.target.value)} /></label>
    <fieldset>
      <legend>쓰는 곳</legend>
      {(['AGENT', 'SERVER'] as const).map(value => <label key={value}>
        <input type="radio" name="kind" checked={kind === value} onChange={() => { setKind(value); setSelected(defaultScopes(value)); }} />
        <span>{kindLabels[value]}<small>{value === 'AGENT' ? '자기가 만든 예약만 보고, 고객 연락처는 볼 수 없습니다' : '모든 예약과 고객 연락처를 볼 수 있습니다'}</small></span>
      </label>)}
    </fieldset>
    <fieldset>
      <legend>권한</legend>
      {scopes.filter(scope => kind === 'SERVER' || !scope.serverOnly).map(scope => <label key={scope.value}>
        <input type="checkbox" checked={selected.includes(scope.value)} onChange={event => setSelected(event.target.checked
          ? [...selected, scope.value] : selected.filter(value => value !== scope.value))} />
        <span>{scope.label}</span>
      </label>)}
    </fieldset>
    <label>마지막으로 쓸 수 있는 날 (선택)<input type="date" value={lastDay} onChange={event => setLastDay(event.target.value)} />
      <small>비워 두면 폐기할 때까지 쓸 수 있습니다.</small></label>
    <footer>
      <button type="button" className="secondary-button" disabled={busy} onClick={close}>취소</button>
      <button type="submit" className="admin-action admin-action--success" disabled={busy || !name.trim() || !selected.length}>
        {busy ? <Loader2 className="spin" /> : <KeyRound />}발급</button>
    </footer>
  </Dialog>;
}

function RevokeDialog({ apiKey, notify, onRevoked, close }: { apiKey: ApiKey; notify: Notify; onRevoked: () => void; close: () => void }) {
  const [busy, setBusy] = useState(false);

  async function revoke() {
    setBusy(true);
    try {
      await api.revokeApiKey(apiKey.apiKeyId);
      notify(`${apiKey.name} 키를 폐기했습니다.`, 'success');
      onRevoked();
      close();
    } catch (error) {
      notify((error as Error).message, 'error');
      setBusy(false);
    }
  }

  return <Dialog title="키 폐기" about={`${apiKey.name} · 끝자리 ${apiKey.hint}`} busy={busy} close={close} submit={() => void revoke()}>
    <p>이 키를 쓰는 곳은 바로 연결이 끊기고, 폐기한 키는 되살릴 수 없습니다. 이미 만든 예약은 그대로 남습니다.</p>
    <footer>
      <button type="button" className="secondary-button" disabled={busy} onClick={close}>닫기</button>
      <button type="submit" className="admin-action admin-action--danger" disabled={busy}>{busy && <Loader2 className="spin" />}폐기 확정</button>
    </footer>
  </Dialog>;
}
