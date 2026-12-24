import { useEffect, useState } from 'react';
import { CalendarClock, Loader2, Pencil, Plus } from 'lucide-react';
import { ApiError, api } from './api';
import { formatMoney } from './EventCard';
import { Dialog, PagedList, usePages, type Notify, type PanelProps } from './bookingAdminParts';
import { formatPeriod, formatTime } from './pay/slotTime';
import { DEFAULT_TIME_ZONE, addMinutes, minutesBetween, withOffset } from './slotClock';
import type { AdminOffering, AdminSlot, SlotInput } from './types';

function today() {
  const now = new Date();
  return `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')}`;
}

export function BookingCatalog({ version, notify, showBookings }: PanelProps & { showBookings: (slot: AdminSlot) => void }) {
  const [offerings, setOfferings] = useState<AdminOffering[]>();
  const [failed, setFailed] = useState(false);
  const [changes, setChanges] = useState(0);
  const [offeringId, setOfferingId] = useState('');
  const [firstDay, setFirstDay] = useState(today);
  const [editing, setEditing] = useState<{ offering?: AdminOffering } | { slot?: AdminSlot; offeringId: string }>();
  const selected = offerings?.find(offering => offering.offeringId === offeringId);

  useEffect(() => {
    let stale = false;
    setFailed(false);
    api.adminOfferings()
      .then(next => { if (!stale) setOfferings(next); })
      .catch(error => { if (!stale) { setFailed(true); notify((error as Error).message, 'error'); } });
    return () => { stale = true; };
  }, [version, changes, notify]);

  function saved() {
    setEditing(undefined);
    setChanges(value => value + 1);
  }

  return <>
    <header className="seller-section-header booking-key-header">
      <div><h2>상품과 시간</h2><span>여기에 등록한 시간을 AI 에이전트와 사업자 서버가 예약합니다.</span></div>
      <button className="secondary-button" disabled={!offerings} onClick={() => setEditing({})}><Plus />새 상품</button>
    </header>
    {!offerings ? (failed
      ? <div className="admin-empty"><strong>상품을 불러오지 못했습니다</strong></div>
      : <div className="content-state"><Loader2 className="spin" />상품을 불러오는 중입니다</div>)
      : offerings.length === 0 ? <div className="admin-empty"><CalendarClock /><strong>등록한 상품이 없습니다</strong>먼저 상품을 등록하고 시간을 추가해 주세요.</div>
        : <>
          <div className="booking-toolbar">
            <div className="booking-catalog-filter">
              <label>상품<select value={selected ? offeringId : ''} onChange={event => setOfferingId(event.target.value)}>
                <option value="">모든 상품</option>
                {offerings.map(offering => <option key={offering.offeringId} value={offering.offeringId}>{offering.title}</option>)}
              </select></label>
              <label>이 날부터<input type="date" value={firstDay} onChange={event => { if (event.target.value) setFirstDay(event.target.value); }} /></label>
              {selected && <button className="secondary-button" onClick={() => setEditing({ offering: selected })}><Pencil />상품 고치기</button>}
              <button className="secondary-button" onClick={() => setEditing({ offeringId: selected?.offeringId ?? offerings[0].offeringId })}><Plus />시간 추가</button>
            </div>
            {selected?.description && <p className="booking-catalog-about">{selected.description}</p>}
          </div>
          <Slots offeringId={selected?.offeringId} firstDay={firstDay} refresh={`${version} ${changes}`} notify={notify}
            edit={slot => setEditing({ slot, offeringId: slot.offeringId })} showBookings={showBookings} />
        </>}
    {editing && ('offeringId' in editing
      ? <SlotDialog {...editing} offerings={offerings!} notify={notify} close={() => setEditing(undefined)} onSaved={saved} />
      : <OfferingDialog {...editing} notify={notify} close={() => setEditing(undefined)}
        onSaved={offering => { setOfferingId(offering?.offeringId ?? offeringId); saved(); }} />)}
  </>;
}

function Slots({ offeringId, firstDay, refresh, notify, edit, showBookings }: {
  offeringId?: string;
  firstDay: string;
  refresh: string;
  notify: Notify;
  edit: (slot: AdminSlot) => void;
  showBookings: (slot: AdminSlot) => void;
}) {
  const pages = usePages(`${offeringId} ${firstDay}`, refresh,
    cursor => api.adminSlots({ from: new Date(`${firstDay}T00:00`).toISOString(), offeringId, cursor }), notify);

  return <PagedList name="시간을" pages={pages} empty={<><CalendarClock /><strong>이 날부터 등록한 시간이 없습니다</strong></>}>
    {slot => {
      const state = slotState(slot);
      return <article key={slot.slotId} className={state === '예약 받는 중' ? undefined : 'booking-list__inactive'}>
        <header>
          <div><strong>{slot.title}</strong><small>{formatPeriod(slot.startsAt, slot.endsAt)}</small></div>
          <div><span>{state}</span><strong>{formatMoney(slot.unitPrice.amount)}</strong></div>
        </header>
        <dl>
          <div><dt>남은 자리</dt><dd>{slot.availableQuantity} / {slot.capacity}명</dd></div>
          <div><dt>예약 한 번에</dt><dd>최대 {slot.maxQuantityPerBooking}명</dd></div>
          <div><dt>예약 마감</dt><dd>{slot.salesEndAt === slot.startsAt ? '시작할 때' : formatTime(slot.salesEndAt)}</dd></div>
          <div><dt>고객 취소 기한</dt><dd>{slot.refundableUntil ? formatTime(slot.refundableUntil) : '취소 요청을 받지 않음'}</dd></div>
        </dl>
        <footer>
          <button className="admin-action" onClick={() => showBookings(slot)}>예약 보기</button>
          <button className="admin-action" onClick={() => edit(slot)}>고치기</button>
        </footer>
      </article>;
    }}
  </PagedList>;
}

function slotState(slot: AdminSlot) {
  if (slot.status === 'CLOSED') return '판매 중지';
  if (new Date(slot.salesEndAt) <= new Date()) return '예약 마감';
  return slot.availableQuantity ? '예약 받는 중' : '매진';
}

/** 저장하고 결과를 알린다. 다른 곳에서 먼저 바꿨으면 창을 닫고 목록을 다시 읽어 지금 내용을 보여준다. */
function useSave<T>(notify: Notify, onSaved: (value?: T) => void) {
  const [busy, setBusy] = useState(false);

  async function save(request: () => Promise<T>, message: string) {
    setBusy(true);
    try {
      const value = await request();
      notify(message, 'success');
      onSaved(value);
    } catch (error) {
      notify((error as Error).message, 'error');
      if (error instanceof ApiError && error.code === 'EDIT_CONFLICT') onSaved();
      else setBusy(false);
    }
  }

  return { busy, save };
}

/** @param offering 없으면 새로 등록한다 */
function OfferingDialog({ offering, notify, close, onSaved }: {
  offering?: AdminOffering;
  notify: Notify;
  close: () => void;
  onSaved: (offering?: AdminOffering) => void;
}) {
  const [id] = useState(() => offering?.offeringId ?? crypto.randomUUID());
  const [title, setTitle] = useState(offering?.title ?? '');
  const [description, setDescription] = useState(offering?.description ?? '');
  const { busy, save } = useSave(notify, onSaved);

  return <Dialog title={offering ? '상품 고치기' : '새 상품'} busy={busy} close={close}
    submit={() => void save(() => api.saveOffering(id, { title: title.trim(), description: description.trim() || undefined }, offering?.updatedAt),
      offering ? '상품을 고쳤습니다.' : '상품을 등록했습니다. 이제 시간을 추가해 주세요.')}>
    <label>이름<input autoFocus required maxLength={100} placeholder="예: 도자기 원데이 클래스" value={title} onChange={event => setTitle(event.target.value)} />
      {offering && <small>이미 들어온 예약에는 예약할 때의 이름이 남습니다.</small>}</label>
    <label>설명 (선택)<textarea maxLength={2000} value={description} onChange={event => setDescription(event.target.value)} /></label>
    <footer>
      <button type="button" className="secondary-button" disabled={busy} onClick={close}>취소</button>
      <button type="submit" className="admin-action admin-action--success" disabled={busy || !title.trim()}>{busy && <Loader2 className="spin" />}저장</button>
    </footer>
  </Dialog>;
}

/** @param slot 없으면 새로 등록한다 */
function SlotDialog({ slot, offeringId, offerings, notify, close, onSaved }: {
  slot?: AdminSlot;
  offeringId: string;
  offerings: AdminOffering[];
  notify: Notify;
  close: () => void;
  onSaved: () => void;
}) {
  const timeZone = slot?.timeZone ?? DEFAULT_TIME_ZONE;
  const taken = slot ? slot.capacity - slot.availableQuantity : 0;
  const [id] = useState(() => slot?.slotId ?? crypto.randomUUID());
  const [form, setForm] = useState({
    offeringId,
    startsAt: slot?.startsAt.slice(0, 16) ?? '',
    endsAt: slot?.endsAt.slice(0, 16) ?? '',
    capacity: String(slot?.capacity ?? ''),
    price: String(slot?.unitPrice.amount ?? ''),
    maxQuantity: String(slot?.maxQuantityPerBooking ?? 4),
    salesEndAt: slot && slot.salesEndAt !== slot.startsAt ? slot.salesEndAt.slice(0, 16) : '',
    refundableUntil: slot?.refundableUntil?.slice(0, 16) ?? '',
    open: slot?.status !== 'CLOSED'
  });
  const [problem, setProblem] = useState<string>();
  const { busy, save } = useSave(notify, onSaved);
  const set = (values: Partial<typeof form>) => setForm(current => ({ ...current, ...values }));

  /** 시작을 옮기면 길이를 그대로 두고 종료도 옮긴다. 종료를 먼저 적었으면 그대로 둔다. */
  function moveStart(startsAt: string) {
    if (!startsAt || (!form.startsAt && form.endsAt)) return set({ startsAt });
    const length = form.startsAt ? minutesBetween(form.startsAt, form.endsAt || addMinutes(form.startsAt, 60)) : 60;
    set({ startsAt, endsAt: addMinutes(startsAt, length) });
  }

  function submit() {
    // 화면에는 분까지만 보인다. 고치지 않은 시각은 받은 그대로 돌려보내 초가 사라지지 않게 한다.
    const time = (clock: string, original?: string) => clock === original?.slice(0, 16) ? original : withOffset(clock, timeZone);
    const input: SlotInput = {
      offeringId: form.offeringId, timeZone,
      startsAt: time(form.startsAt, slot?.startsAt), endsAt: time(form.endsAt, slot?.endsAt),
      status: form.open ? 'OPEN' : 'CLOSED',
      capacity: Number(form.capacity), maxQuantityPerBooking: Number(form.maxQuantity),
      unitPrice: { amount: Number(form.price), currency: 'KRW' },
      salesEndAt: form.salesEndAt ? time(form.salesEndAt, slot?.salesEndAt) : undefined,
      refundableUntil: form.refundableUntil ? time(form.refundableUntil, slot?.refundableUntil) : undefined
    };
    const found = findProblem(input, !slot);
    setProblem(found);
    if (!found) void save(() => api.saveSlot(id, input, slot?.updatedAt), slot ? '시간을 고쳤습니다.' : '시간을 등록했습니다.');
  }

  return <Dialog title={slot ? '시간 고치기' : '시간 추가'} about={slot?.title} busy={busy} close={close} submit={submit}>
    {taken > 0 && <p>이미 {taken}자리가 잡혀 있어 상품과 시작·종료 시각은 바꿀 수 없습니다. 바꾼 가격과 고객 취소 기한은 새로 들어오는 예약에만 적용합니다.</p>}
    {timeZone !== DEFAULT_TIME_ZONE && <p>모든 시각은 {timeZone} 기준입니다.</p>}
    <label>상품<select disabled={taken > 0} value={form.offeringId} onChange={event => set({ offeringId: event.target.value })}>
      {offerings.map(offering => <option key={offering.offeringId} value={offering.offeringId}>{offering.title}</option>)}
    </select></label>
    <div className="booking-form-row">
      <label>시작<input type="datetime-local" autoFocus required max="2999-12-31T23:59" disabled={taken > 0} value={form.startsAt} onChange={event => moveStart(event.target.value)} /></label>
      <label>종료<input type="datetime-local" required max="2999-12-31T23:59" disabled={taken > 0} value={form.endsAt} onChange={event => set({ endsAt: event.target.value })} /></label>
    </div>
    <div className="booking-form-row">
      <label>정원<input type="number" required min={Math.max(taken, 1)} max={10000} value={form.capacity} onChange={event => set({ capacity: event.target.value })} /></label>
      <label>한 명 가격 (원)<input type="number" required min={0} max={99999999} value={form.price} onChange={event => set({ price: event.target.value })} /></label>
      <label>예약 한 번에 최대<input type="number" required min={1} max={100} value={form.maxQuantity} onChange={event => set({ maxQuantity: event.target.value })} /></label>
    </div>
    <label>예약 마감 (선택)<input type="datetime-local" max="2999-12-31T23:59" value={form.salesEndAt} onChange={event => set({ salesEndAt: event.target.value })} />
      <small>비워 두면 시작할 때까지 예약을 받습니다.</small></label>
    <label>고객 취소 기한 (선택)<input type="datetime-local" max="2999-12-31T23:59" value={form.refundableUntil} onChange={event => set({ refundableUntil: event.target.value })} />
      <small>이때까지 고객이 취소를 요청할 수 있습니다. 비워 두면 요청을 받지 않습니다.</small></label>
    <fieldset><label><input type="checkbox" checked={form.open} onChange={event => set({ open: event.target.checked })} />
      <span>예약 받기<small>끄면 새 예약을 받지 않습니다. 이미 확정한 예약은 그대로 남습니다.</small></span></label></fieldset>
    {problem && <p className="form-problem" role="alert">{problem}</p>}
    <footer>
      <button type="button" className="secondary-button" disabled={busy} onClick={close}>취소</button>
      <button type="submit" className="admin-action admin-action--success" disabled={busy}>{busy && <Loader2 className="spin" />}저장</button>
    </footer>
  </Dialog>;
}

function findProblem({ startsAt, endsAt, salesEndAt, refundableUntil }: SlotInput, isNew: boolean) {
  const end = new Date(endsAt);
  if (isNew && new Date(startsAt) <= new Date()) return '시작 시각이 이미 지났습니다.';
  if (end <= new Date(startsAt)) return '종료는 시작보다 뒤여야 합니다.';
  if (salesEndAt && new Date(salesEndAt) > end) return '예약 마감은 종료보다 뒤일 수 없습니다.';
  if (refundableUntil && new Date(refundableUntil) > end) return '고객 취소 기한은 종료보다 뒤일 수 없습니다.';
  return undefined;
}
