import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { axe } from 'vitest-axe';
import { BookingAdmin } from './BookingAdmin';
import { ApiError, api } from './api';
import type { AdminBooking, AdminSlot, ApiKey, BookingCancellationStatus, CancelledBooking, Merchant } from './types';

vi.mock('./api', async importOriginal => ({
  ApiError: (await importOriginal<typeof import('./api')>()).ApiError,
  api: {
    adminBookings: vi.fn(),
    cancelledBookings: vi.fn(),
    adminOfferings: vi.fn(),
    saveOffering: vi.fn(),
    adminSlots: vi.fn(),
    saveSlot: vi.fn(),
    approveBookingCancellation: vi.fn(),
    rejectBookingCancellation: vi.fn(),
    apiKeys: vi.fn(),
    issueApiKey: vi.fn(),
    revokeApiKey: vi.fn(),
    merchants: vi.fn(),
    registerMerchant: vi.fn(),
    renameMerchant: vi.fn(),
    suspendMerchant: vi.fn(),
    resumeMerchant: vi.fn()
  }
}));

const pottery = { offeringId: 'pottery', title: '도자기 클래스', description: '물레 체험', updatedAt: '2027-01-01T00:00:00.123456Z' };
const concert = { offeringId: 'concert', title: '재즈 공연', updatedAt: '2027-01-02T00:00:00Z' };

function slot(changes: Partial<AdminSlot> = {}): AdminSlot {
  return {
    slotId: 'slot-1', offeringId: 'pottery', title: '도자기 클래스', timeZone: 'Asia/Seoul', status: 'OPEN',
    startsAt: '2998-01-09T14:00:30+09:00', endsAt: '2998-01-09T16:00:00+09:00', salesEndAt: '2998-01-09T14:00:30+09:00',
    unitPrice: { amount: 35000, currency: 'KRW' }, capacity: 10, availableQuantity: 10, maxQuantityPerBooking: 4,
    updatedAt: '2027-01-03T00:00:00.654321Z', ...changes
  };
}

const notify = vi.fn();
const refreshWaiting = vi.fn();

function booking(id: string, status: BookingCancellationStatus = 'AWAITING_APPROVAL', refund = 70000): CancelledBooking {
  return {
    bookingId: id, status: status === 'COMPLETED' ? 'CANCELLED' : 'CONFIRMED', quantity: 2, totalPrice: { amount: refund },
    createdAt: '2027-01-04T09:30:00+09:00',
    slot: { slotId: 'slot-1', title: '도자기 클래스', startsAt: '2027-01-09T14:00:00+09:00', endsAt: '2027-01-09T16:00:00+09:00' },
    customer: { reference: `cust-${id}`, name: '김고객', phone: '010-1234-5678' },
    cancellation: { status, refund: { amount: refund }, reason: '일정이 바뀌었습니다', requestedAt: '2027-01-05T10:00:00+09:00' }
  };
}

const open = (waiting = 1) => render(<BookingAdmin waiting={waiting} refreshWaiting={refreshWaiting} close={vi.fn()} notify={notify} />);

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(api.cancelledBookings).mockResolvedValue({ items: [booking('B-1')] });
  vi.mocked(api.apiKeys).mockResolvedValue([]);
  vi.mocked(api.adminBookings).mockResolvedValue({ items: [] });
  vi.mocked(api.adminOfferings).mockResolvedValue([pottery, concert]);
  vi.mocked(api.adminSlots).mockResolvedValue({ items: [slot()] });
});

describe('Cancellation requests', () => {
  it('refunds only after the merchant confirms the amount', async () => {
    vi.mocked(api.approveBookingCancellation).mockResolvedValue(booking('B-1', 'COMPLETED'));
    const { container } = open();

    expect(await screen.findByText('2027년 1월 9일 (토) 14:00~16:00 · 2명')).toBeInTheDocument();
    expect(screen.getByText('김고객 · 010-1234-5678')).toBeInTheDocument();
    expect(screen.getByText('일정이 바뀌었습니다')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '승인' }));
    const dialog = screen.getByRole('dialog', { name: '취소 승인' });
    expect(dialog).toHaveTextContent('₩70,000을 결제사에 환불 요청합니다. 시작한 환불은 되돌릴 수 없습니다.');
    expect((await axe(container)).violations).toEqual([]);
    expect(api.approveBookingCancellation).not.toHaveBeenCalled();
    vi.mocked(api.cancelledBookings).mockResolvedValue({ items: [] });
    fireEvent.click(within(dialog).getByRole('button', { name: '승인하고 환불' }));

    expect(await screen.findByText('승인을 기다리는 취소 요청이 없습니다')).toBeInTheDocument();
    expect(api.approveBookingCancellation).toHaveBeenCalledExactlyOnceWith('B-1');
    expect(notify).toHaveBeenCalledWith('₩70,000을 환불하고 예약을 취소했습니다.', 'success');
    expect(refreshWaiting).toHaveBeenCalled();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it.each([
    ['PROCESSING', '환불을 시작했습니다. 결제사의 결과를 확인하면 예약이 취소됩니다.', 'info'],
    ['FAILED', '결제사가 환불을 거절했습니다. 예약은 그대로 유효합니다.', 'error']
  ] as const)('does not call an unfinished refund done: %s', async (status, message, tone) => {
    vi.mocked(api.approveBookingCancellation).mockResolvedValue(booking('B-1', status));
    open();
    fireEvent.click(await screen.findByRole('button', { name: '승인' }));
    fireEvent.click(screen.getByRole('button', { name: '승인하고 환불' }));

    await waitFor(() => expect(notify).toHaveBeenCalledWith(message, tone));
  });

  it('does not promise a refund for a free booking', async () => {
    vi.mocked(api.cancelledBookings).mockResolvedValue({ items: [booking('B-1', 'AWAITING_APPROVAL', 0)] });
    vi.mocked(api.approveBookingCancellation).mockResolvedValue(booking('B-1', 'COMPLETED', 0));
    open();
    fireEvent.click(await screen.findByRole('button', { name: '승인' }));

    expect(screen.getByRole('dialog')).toHaveTextContent('돌려줄 금액이 없습니다.');
    fireEvent.click(screen.getByRole('button', { name: '승인하고 취소' }));
    await waitFor(() => expect(notify).toHaveBeenCalledWith('예약을 취소했습니다.', 'success'));
  });

  it('asks for a reason before rejecting and keeps it when the request fails', async () => {
    vi.mocked(api.rejectBookingCancellation).mockRejectedValueOnce(new TypeError('연결이 끊겼습니다'))
      .mockResolvedValue(booking('B-1', 'REJECTED'));
    open();
    fireEvent.click(await screen.findByRole('button', { name: '거절' }));
    const confirm = screen.getByRole('button', { name: '거절 확정' });
    expect(confirm).toBeDisabled();
    fireEvent.change(screen.getByRole('textbox'), { target: { value: ' 재료를 준비했습니다 ' } });
    fireEvent.click(confirm);

    await waitFor(() => expect(notify).toHaveBeenCalledWith('연결이 끊겼습니다', 'error'));
    expect(screen.getByRole('textbox')).toHaveValue(' 재료를 준비했습니다 ');
    fireEvent.click(confirm);
    await waitFor(() => expect(notify).toHaveBeenCalledWith('취소 요청을 거절했습니다. 예약은 그대로 유효합니다.', 'success'));
    expect(api.rejectBookingCancellation).toHaveBeenLastCalledWith('B-1', '재료를 준비했습니다');
  });

  it('shows the current list when someone else has already decided', async () => {
    vi.mocked(api.approveBookingCancellation).mockRejectedValue(new ApiError('이미 거절한 취소 요청입니다.', 409));
    open();
    fireEvent.click(await screen.findByRole('button', { name: '승인' }));
    vi.mocked(api.cancelledBookings).mockResolvedValue({ items: [] });
    fireEvent.click(screen.getByRole('button', { name: '승인하고 환불' }));

    expect(await screen.findByText('승인을 기다리는 취소 요청이 없습니다')).toBeInTheDocument();
    expect(notify).toHaveBeenCalledWith('이미 거절한 취소 요청입니다.', 'error');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('offers no decision on finished requests and reads further pages', async () => {
    open();
    await screen.findByRole('button', { name: '승인' });
    vi.mocked(api.cancelledBookings).mockImplementation(async (_, cursor) => cursor
      ? { items: [booking('B-3', 'FAILED')] } : { items: [booking('B-2', 'FAILED')], nextCursor: 'next' });
    fireEvent.click(screen.getByRole('button', { name: '환불 실패' }));

    expect(await screen.findByText('B-2')).toBeInTheDocument();
    expect(screen.queryByText('B-1')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '더 보기' }));
    expect(await screen.findByText('B-3')).toBeInTheDocument();
    expect(screen.getByText('B-2')).toBeInTheDocument();
    expect(api.cancelledBookings).toHaveBeenLastCalledWith('FAILED', 'next');
    expect(screen.queryByRole('button', { name: '더 보기' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '승인' })).not.toBeInTheDocument();
  });

  it('ignores a slow answer for a filter that is no longer chosen', async () => {
    let answerFirst!: (page: { items: CancelledBooking[] }) => void;
    vi.mocked(api.cancelledBookings).mockImplementation(status => status === 'AWAITING_APPROVAL'
      ? new Promise(resolve => { answerFirst = resolve; }) : Promise.resolve({ items: [booking('B-2', 'REJECTED')] }));
    open();
    fireEvent.click(screen.getByRole('button', { name: '거절함' }));
    expect(await screen.findByText('B-2')).toBeInTheDocument();
    answerFirst({ items: [booking('B-1')] });
    await Promise.resolve();

    expect(screen.queryByText('B-1')).not.toBeInTheDocument();
  });
});

describe('API keys', () => {
  const key = (id: string, more: Partial<ApiKey> = {}): ApiKey => ({
    apiKeyId: id, name: `키 ${id}`, kind: 'AGENT', scopes: ['slots:read', 'cancellations:request'], hint: 'a1b2',
    createdAt: '2026-12-01T00:00:00Z', ...more
  });

  async function openKeys() {
    const view = open();
    fireEvent.click(screen.getByRole('button', { name: 'API 키' }));
    await screen.findByRole('button', { name: '새 키 발급' });
    return view;
  }

  it('shows the issued key once', async () => {
    vi.mocked(api.issueApiKey).mockResolvedValue({ ...key('K-1'), key: 'esk_agent_secret' });
    const { container } = await openKeys();
    fireEvent.click(screen.getByRole('button', { name: '새 키 발급' }));
    expect(screen.queryByLabelText(/취소 승인/)).not.toBeInTheDocument();
    expect((await axe(container)).violations).toEqual([]);
    fireEvent.change(screen.getByLabelText('이름'), { target: { value: ' 상담 에이전트 ' } });
    fireEvent.change(screen.getByLabelText(/마지막으로 쓸 수 있는 날/), { target: { value: '2027-01-31' } });
    fireEvent.click(screen.getByRole('button', { name: '발급' }));

    expect(await screen.findByLabelText('API 키')).toHaveValue('esk_agent_secret');
    expect(api.issueApiKey).toHaveBeenCalledExactlyOnceWith({
      name: '상담 에이전트', kind: 'AGENT',
      scopes: ['slots:read', 'bookings:read', 'bookings:write', 'cancellations:request'],
      expiresAt: new Date('2027-01-31T23:59:59').toISOString()
    });
    expect((await axe(container)).violations).toEqual([]);
    fireEvent.mouseDown(container.querySelector('.modal-backdrop')!);
    expect(screen.getByLabelText('API 키')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '옮겨 두었습니다' }));
    expect(screen.queryByDisplayValue('esk_agent_secret')).not.toBeInTheDocument();
  });

  it('gives a server key the right to refund without approval only when it is chosen', async () => {
    vi.mocked(api.issueApiKey).mockResolvedValue({ ...key('K-1'), key: 'esk_server_secret' });
    await openKeys();
    fireEvent.click(screen.getByRole('button', { name: '새 키 발급' }));
    fireEvent.change(screen.getByLabelText('이름'), { target: { value: '예약 서버' } });
    fireEvent.click(screen.getByLabelText(/사업자 서버/));

    const approval = screen.getByLabelText(/취소 승인/);
    expect(approval).not.toBeChecked();
    expect(screen.getByLabelText('상품과 시간 등록')).toBeChecked();
    fireEvent.click(approval);
    // 에이전트로 되돌리면 에이전트에 줄 수 없는 권한은 보내지 않는다.
    fireEvent.click(screen.getByLabelText(/AI 에이전트/));
    fireEvent.click(screen.getByRole('button', { name: '발급' }));
    await waitFor(() => expect(vi.mocked(api.issueApiKey).mock.calls[0][0].scopes)
      .toEqual(['slots:read', 'bookings:read', 'bookings:write', 'cancellations:request']));
  });

  it('revokes a key after confirmation and leaves unusable keys alone', async () => {
    vi.mocked(api.apiKeys).mockResolvedValue([
      key('K-1'), key('K-2', { expiresAt: '2026-01-01T00:00:00Z' }), key('K-3', { revokedAt: '2026-12-02T00:00:00Z' })
    ]);
    vi.mocked(api.revokeApiKey).mockResolvedValue(key('K-1', { revokedAt: '2026-12-24T00:00:00Z' }));
    await openKeys();

    expect(await screen.findByText('만료됨')).toBeInTheDocument();
    expect(screen.getByText('폐기됨')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '폐기' }));
    expect(api.revokeApiKey).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: '폐기 확정' }));

    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(api.revokeApiKey).toHaveBeenCalledExactlyOnceWith('K-1');
    expect(api.apiKeys).toHaveBeenCalledTimes(2);
  });
});

describe('Bookings', () => {
  it('opens with confirmed bookings when no cancellation is waiting', async () => {
    const waitingForPayment: AdminBooking = {
      ...booking('B-2'), status: 'AWAITING_PAYMENT', customer: { reference: 'chat-7' }, cancellation: undefined,
      expiresAt: '2027-01-04T09:40:00+09:00'
    };
    vi.mocked(api.adminBookings).mockImplementation(async ({ status }) => ({
      items: status === 'CONFIRMED' ? [booking('B-1')] : [waitingForPayment]
    }));
    const { container } = open(0);

    expect(await screen.findByText('2027년 1월 9일 (토) 14:00~16:00 · 2명')).toBeInTheDocument();
    expect(screen.getByText('김고객 · 010-1234-5678')).toBeInTheDocument();
    expect(screen.getByText('2027년 1월 4일 (월) 09:30')).toBeInTheDocument();
    expect(screen.getByText('승인 대기')).toBeInTheDocument();
    expect((await axe(container)).violations).toEqual([]);

    fireEvent.click(screen.getByRole('button', { name: '결제 대기' }));
    expect(await screen.findByText('연락처를 아직 받지 않음')).toBeInTheDocument();
    expect(screen.getByText('2027년 1월 4일 (월) 09:40')).toBeInTheDocument();
    expect(screen.queryByText('B-1')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '전체' }));
    await waitFor(() => expect(api.adminBookings).toHaveBeenLastCalledWith({ status: undefined, slotId: undefined, cursor: undefined }));
  });

  it('shows who booked one slot until the merchant asks for all again', async () => {
    open(0);
    fireEvent.click(screen.getByRole('button', { name: '상품과 시간' }));
    fireEvent.click(await screen.findByRole('button', { name: '예약 보기' }));

    expect(await screen.findByText('2998년 1월 9일 (화) 14:00~16:00')).toBeInTheDocument();
    expect(api.adminBookings).toHaveBeenLastCalledWith({ status: 'CONFIRMED', slotId: 'slot-1', cursor: undefined });
    fireEvent.click(screen.getByRole('button', { name: '모든 시간 보기' }));
    await waitFor(() => expect(api.adminBookings).toHaveBeenLastCalledWith({ status: 'CONFIRMED', slotId: undefined, cursor: undefined }));
  });
});

describe('Catalog', () => {
  async function openCatalog() {
    const view = open(0);
    fireEvent.click(screen.getByRole('button', { name: '상품과 시간' }));
    await screen.findByRole('button', { name: '고치기' });
    return view;
  }
  const field = (name: string | RegExp) => screen.getByLabelText(name);
  const type = (name: string | RegExp, value: string) => fireEvent.change(field(name), { target: { value } });
  const save = () => fireEvent.click(screen.getByRole('button', { name: '저장' }));

  it('registers the first offering and then a slot in Korean time', async () => {
    vi.mocked(api.adminOfferings).mockResolvedValueOnce([]);
    vi.mocked(api.saveOffering).mockResolvedValue(concert);
    vi.mocked(api.saveSlot).mockResolvedValue(slot());
    const { container } = open(0);
    fireEvent.click(screen.getByRole('button', { name: '상품과 시간' }));
    expect(await screen.findByText('등록한 상품이 없습니다')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '새 상품' }));
    type('이름', ' 재즈 공연 ');
    save();

    // 방금 등록한 상품이 골라져 있어 바로 시간을 넣을 수 있다.
    await waitFor(() => expect(screen.getByRole('combobox', { name: '상품' })).toHaveValue('concert'));
    const [offeringId, offering, seen] = vi.mocked(api.saveOffering).mock.calls[0];
    expect(offeringId).toMatch(/^[0-9a-f-]{36}$/);
    expect([offering, seen]).toEqual([{ title: '재즈 공연', description: undefined }, undefined]);
    fireEvent.click(screen.getByRole('button', { name: '시간 추가' }));
    type('시작', '2998-03-01T19:00');
    expect(field('종료')).toHaveValue('2998-03-01T20:00');
    type('종료', '2998-03-01T21:30');
    type('시작', '2998-03-02T19:00');
    expect(field('종료')).toHaveValue('2998-03-02T21:30');
    type('정원', '80');
    type('한 명 가격 (원)', '55000');
    type(/고객 취소 기한/, '2998-03-01T18:00');
    expect((await axe(container)).violations).toEqual([]);
    save();

    await waitFor(() => expect(notify).toHaveBeenCalledWith('시간을 등록했습니다.', 'success'));
    const [slotId, input, seenSlot] = vi.mocked(api.saveSlot).mock.calls[0];
    expect(slotId).toMatch(/^[0-9a-f-]{36}$/);
    expect(input).toEqual({
      offeringId: 'concert', timeZone: 'Asia/Seoul', startsAt: '2998-03-02T19:00:00+09:00', endsAt: '2998-03-02T21:30:00+09:00',
      status: 'OPEN', capacity: 80, maxQuantityPerBooking: 4, unitPrice: { amount: 55000, currency: 'KRW' },
      salesEndAt: undefined, refundableUntil: '2998-03-01T18:00:00+09:00'
    });
    expect(seenSlot).toBeUndefined();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('keeps what was not changed and what was already sold', async () => {
    vi.mocked(api.adminSlots).mockResolvedValue({ items: [slot({ availableQuantity: 7, refundableUntil: '2998-01-08T14:00:15+09:00' })] });
    vi.mocked(api.saveSlot).mockResolvedValue(slot());
    await openCatalog();
    fireEvent.click(screen.getByRole('button', { name: '고치기' }));

    const dialog = screen.getByRole('dialog', { name: '시간 고치기' });
    expect(dialog).toHaveTextContent('이미 3자리가 잡혀 있어');
    expect(field('시작')).toBeDisabled();
    expect(field('종료')).toBeDisabled();
    expect(within(dialog).getByRole('combobox')).toBeDisabled();
    type('정원', '2');
    save();
    expect(api.saveSlot).not.toHaveBeenCalled();
    type('정원', '3');
    fireEvent.click(field(/예약 받기/));
    save();

    await waitFor(() => expect(api.saveSlot).toHaveBeenCalledExactlyOnceWith('slot-1', {
      offeringId: 'pottery', timeZone: 'Asia/Seoul', startsAt: '2998-01-09T14:00:30+09:00', endsAt: '2998-01-09T16:00:00+09:00',
      status: 'CLOSED', capacity: 3, maxQuantityPerBooking: 4, unitPrice: { amount: 35000, currency: 'KRW' },
      salesEndAt: undefined, refundableUntil: '2998-01-08T14:00:15+09:00'
    }, '2027-01-03T00:00:00.654321Z'));
  });

  it.each([
    ['시작', '2020-01-01T10:00', '시작 시각이 이미 지났습니다.'],
    ['종료', '2998-01-01T10:00', '종료는 시작보다 뒤여야 합니다.'],
    [/예약 마감/, '2998-01-01T12:00', '예약 마감은 종료보다 뒤일 수 없습니다.'],
    [/고객 취소 기한/, '2998-01-01T12:00', '고객 취소 기한은 종료보다 뒤일 수 없습니다.']
  ])('explains times that do not fit together: %s', async (name, value, message) => {
    await openCatalog();
    fireEvent.click(screen.getByRole('button', { name: '시간 추가' }));
    type('시작', '2998-01-01T10:00');
    type('정원', '5');
    type('한 명 가격 (원)', '0');
    type(name, value);
    save();

    expect(screen.getByRole('alert')).toHaveTextContent(message);
    expect(api.saveSlot).not.toHaveBeenCalled();
  });

  it('keeps the form when saving fails and reloads when someone else changed the slot', async () => {
    vi.mocked(api.saveSlot).mockRejectedValueOnce(new ApiError('이미 잡힌 수량보다 정원을 줄일 수 없습니다.', 409, 'SLOT_HAS_BOOKINGS'))
      .mockRejectedValue(new ApiError('그사이 다른 곳에서 내용을 바꿨습니다.', 409, 'EDIT_CONFLICT'));
    await openCatalog();
    fireEvent.click(screen.getByRole('button', { name: '고치기' }));
    type('정원', '1');
    save();
    await waitFor(() => expect(notify).toHaveBeenCalledWith('이미 잡힌 수량보다 정원을 줄일 수 없습니다.', 'error'));
    await waitFor(() => expect(screen.getByRole('button', { name: '저장' })).toBeEnabled());
    expect(field('정원')).toHaveValue(1);

    vi.mocked(api.adminSlots).mockResolvedValue({ items: [slot({ capacity: 20, availableQuantity: 0 })] });
    save();
    expect(await screen.findByText('0 / 20명')).toBeInTheDocument();
    expect(screen.getByText('매진')).toBeInTheDocument();
    expect(notify).toHaveBeenLastCalledWith('그사이 다른 곳에서 내용을 바꿨습니다.', 'error');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('narrows the slots by offering and first day', async () => {
    vi.mocked(api.adminSlots).mockResolvedValue({
      items: [slot({ status: 'CLOSED' }), slot({ slotId: 'slot-2', title: '재즈 공연', startsAt: '2020-01-09T14:00:00+09:00', endsAt: '2020-01-09T16:00:00+09:00', salesEndAt: '2020-01-09T14:00:00+09:00' })]
    });
    open(0);
    fireEvent.click(screen.getByRole('button', { name: '상품과 시간' }));
    expect(await screen.findByText('판매 중지')).toBeInTheDocument();
    expect(screen.getByText('예약 마감', { selector: 'span' })).toBeInTheDocument();
    fireEvent.change(screen.getByRole('combobox', { name: '상품' }), { target: { value: 'pottery' } });
    type('이 날부터', '2026-12-01');

    await waitFor(() => expect(api.adminSlots).toHaveBeenLastCalledWith(
      { from: new Date('2026-12-01T00:00').toISOString(), offeringId: 'pottery', cursor: undefined }));
    expect(screen.getByText('물레 체험')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '상품 고치기' }));
    expect(field(/이름/)).toHaveValue('도자기 클래스');
    vi.mocked(api.saveOffering).mockResolvedValue(pottery);
    save();
    await waitFor(() => expect(api.saveOffering).toHaveBeenCalledExactlyOnceWith('pottery',
      { title: '도자기 클래스', description: '물레 체험' }, pottery.updatedAt));
  });
});

describe('사업자', () => {
  const clay: Merchant = { tenantId: 'clay-studio', name: '흙공방', status: 'ACTIVE', createdAt: '2027-01-01T00:00:00Z' };
  const glass: Merchant = { ...clay, tenantId: 'glass-studio', name: '유리공방', status: 'SUSPENDED' };

  async function openMerchants(merchants: Merchant[]) {
    vi.mocked(api.merchants).mockResolvedValue(merchants);
    const view = render(<BookingAdmin operator refreshWaiting={refreshWaiting} close={vi.fn()} notify={notify} />);
    fireEvent.click(screen.getByRole('button', { name: '사업자' }));
    await waitFor(() => expect(screen.queryByText('사업자를 불러오는 중입니다')).not.toBeInTheDocument());
    return view;
  }

  it('is offered to the operator only', () => {
    open(0);
    expect(screen.queryByRole('button', { name: '사업자' })).not.toBeInTheDocument();
  });

  it('registers a merchant and reads the list again', async () => {
    vi.mocked(api.registerMerchant).mockRejectedValueOnce(new ApiError('이미 쓰고 있는 고객사 번호입니다.', 409)).mockResolvedValue(clay);
    const { container } = await openMerchants([]);
    expect(screen.getByText('등록한 사업자가 없습니다')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '사업자 등록' }));
    expect((await axe(container)).violations).toEqual([]);
    fireEvent.change(screen.getByLabelText(/이름/), { target: { value: ' 흙공방 ' } });
    fireEvent.change(screen.getByLabelText(/고객사 번호/), { target: { value: 'clay-studio' } });
    fireEvent.click(screen.getByRole('button', { name: '등록' }));

    // 번호가 겹치면 적은 내용을 두고 고치게 한다.
    await waitFor(() => expect(notify).toHaveBeenCalledWith('이미 쓰고 있는 고객사 번호입니다.', 'error'));
    expect(screen.getByLabelText(/고객사 번호/)).toHaveValue('clay-studio');
    vi.mocked(api.merchants).mockResolvedValue([clay]);
    fireEvent.click(screen.getByRole('button', { name: '등록' }));

    expect(await screen.findByText('고객사 번호 clay-studio')).toBeInTheDocument();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(api.registerMerchant).toHaveBeenLastCalledWith('clay-studio', '흙공방');
    expect((await axe(container)).violations).toEqual([]);
  });

  it('suspends after confirmation, reopens and renames', async () => {
    vi.mocked(api.suspendMerchant).mockResolvedValue(clay);
    vi.mocked(api.resumeMerchant).mockResolvedValue(glass);
    vi.mocked(api.renameMerchant).mockResolvedValue(clay);
    await openMerchants([clay, glass]);

    fireEvent.click(screen.getByRole('button', { name: '이용 중지' }));
    expect(api.suspendMerchant).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole('button', { name: '중지 확정' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(api.suspendMerchant).toHaveBeenCalledExactlyOnceWith('clay-studio');

    fireEvent.click(screen.getByRole('button', { name: '다시 열기' }));
    await waitFor(() => expect(api.resumeMerchant).toHaveBeenCalledExactlyOnceWith('glass-studio'));

    fireEvent.click(screen.getAllByRole('button', { name: '이름 바꾸기' })[0]);
    fireEvent.change(screen.getByRole('textbox'), { target: { value: '흙과 불' } });
    fireEvent.click(screen.getByRole('button', { name: '저장' }));
    await waitFor(() => expect(screen.queryByRole('dialog')).not.toBeInTheDocument());
    expect(api.renameMerchant).toHaveBeenCalledExactlyOnceWith('clay-studio', '흙과 불');
    expect(api.merchants).toHaveBeenCalledTimes(4);
  });
});
