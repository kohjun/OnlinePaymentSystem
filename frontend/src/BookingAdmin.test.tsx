import { fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { axe } from 'vitest-axe';
import { BookingAdmin } from './BookingAdmin';
import { ApiError, api } from './api';
import type { AdminBooking, ApiKey, BookingCancellationStatus } from './types';

vi.mock('./api', async importOriginal => ({
  ApiError: (await importOriginal<typeof import('./api')>()).ApiError,
  api: {
    adminBookings: vi.fn(),
    approveBookingCancellation: vi.fn(),
    rejectBookingCancellation: vi.fn(),
    apiKeys: vi.fn(),
    issueApiKey: vi.fn(),
    revokeApiKey: vi.fn()
  }
}));

const notify = vi.fn();
const refreshWaiting = vi.fn();

function booking(id: string, status: BookingCancellationStatus = 'AWAITING_APPROVAL', refund = 70000): AdminBooking {
  return {
    bookingId: id, quantity: 2,
    slot: { slotId: 'slot-1', title: '도자기 클래스', startsAt: '2027-01-09T14:00:00+09:00', endsAt: '2027-01-09T16:00:00+09:00' },
    customer: { reference: `cust-${id}`, name: '김고객', phone: '010-1234-5678' },
    cancellation: { status, refund: { amount: refund }, reason: '일정이 바뀌었습니다', requestedAt: '2027-01-05T10:00:00+09:00' }
  };
}

const open = () => render(<BookingAdmin waiting={1} refreshWaiting={refreshWaiting} close={vi.fn()} notify={notify} />);

beforeEach(() => {
  vi.resetAllMocks();
  vi.mocked(api.adminBookings).mockResolvedValue({ items: [booking('B-1')] });
  vi.mocked(api.apiKeys).mockResolvedValue([]);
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
    vi.mocked(api.adminBookings).mockResolvedValue({ items: [] });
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
    vi.mocked(api.adminBookings).mockResolvedValue({ items: [booking('B-1', 'AWAITING_APPROVAL', 0)] });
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
    vi.mocked(api.adminBookings).mockResolvedValue({ items: [] });
    fireEvent.click(screen.getByRole('button', { name: '승인하고 환불' }));

    expect(await screen.findByText('승인을 기다리는 취소 요청이 없습니다')).toBeInTheDocument();
    expect(notify).toHaveBeenCalledWith('이미 거절한 취소 요청입니다.', 'error');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('offers no decision on finished requests and reads further pages', async () => {
    open();
    await screen.findByRole('button', { name: '승인' });
    vi.mocked(api.adminBookings).mockImplementation(async (_, cursor) => cursor
      ? { items: [booking('B-3', 'FAILED')] } : { items: [booking('B-2', 'FAILED')], nextCursor: 'next' });
    fireEvent.click(screen.getByRole('button', { name: '환불 실패' }));

    expect(await screen.findByText('B-2')).toBeInTheDocument();
    expect(screen.queryByText('B-1')).not.toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '더 보기' }));
    expect(await screen.findByText('B-3')).toBeInTheDocument();
    expect(screen.getByText('B-2')).toBeInTheDocument();
    expect(api.adminBookings).toHaveBeenLastCalledWith('FAILED', 'next');
    expect(screen.queryByRole('button', { name: '더 보기' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '승인' })).not.toBeInTheDocument();
  });

  it('ignores a slow answer for a filter that is no longer chosen', async () => {
    let answerFirst!: (page: { items: AdminBooking[] }) => void;
    vi.mocked(api.adminBookings).mockImplementation(status => status === 'AWAITING_APPROVAL'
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
