import { fireEvent, render, screen } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { App } from './App';

vi.mock('./api', () => ({
  ApiError: class extends Error {
    constructor(message: string, readonly status: number) { super(message); }
  },
  completeOidcCallbackIfPresent: vi.fn(() => Promise.resolve(false)),
  authToken: { get: vi.fn(() => undefined), set: vi.fn(), clear: vi.fn() },
  api: {
    me: vi.fn(),
    events: vi.fn(),
    listWishlist: vi.fn(),
    notificationInbox: vi.fn(),
    markNotificationRead: vi.fn(),
    tossIntentStatus: vi.fn(),
    bookingCancellationSummary: vi.fn(),
    cancelledBookings: vi.fn(),
    adminBookings: vi.fn(),
    authConfig: vi.fn(() => Promise.resolve({ mode: 'LOCAL', scopes: [] }))
  }
}));

import { ApiError, api, authToken } from './api';

describe('App guest storefront', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.me).mockRejectedValue(new ApiError('Authentication required', 401));
    vi.mocked(api.events).mockResolvedValue({
      content: [], totalElements: 0, totalPages: 0, number: 0, size: 24, first: true, last: true
    } as never);
  });

  it('renders the public marketplace after an unauthenticated identity response', async () => {
    render(<App />);

    expect(await screen.findByRole('heading', { name: '마켓플레이스' })).toBeInTheDocument();
    expect(screen.getByText('방문자')).toBeInTheDocument();
  });

  it('opens login when a guest tries to enter seller tools', async () => {
    render(<App />);

    fireEvent.click(await screen.findByRole('button', { name: /상품 판매/ }));

    expect(await screen.findByRole('heading', { name: '로그인' })).toBeInTheDocument();
    expect(screen.getByText('계속하려면 로그인해 주세요.')).toBeInTheDocument();
  });

  it('drops a sign-in the server no longer accepts before loading the public marketplace', async () => {
    let token: string | undefined = 'signed-before-a-restart';
    vi.mocked(authToken.get).mockImplementation(() => token);
    vi.mocked(authToken.clear).mockImplementation(() => { token = undefined; });
    vi.mocked(api.events).mockImplementation(() => token
      ? Promise.reject(new ApiError('Invalid token', 401))
      : Promise.resolve({ content: [], totalElements: 0, totalPages: 0, number: 0, size: 24, first: true, last: true } as never));

    render(<App />);

    expect(await screen.findByRole('heading', { name: '마켓플레이스' })).toBeInTheDocument();
    expect(screen.getByText('로그인이 만료되었습니다. 다시 로그인해 주세요.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '로그인' })).toBeInTheDocument();
    expect(authToken.clear).toHaveBeenCalledTimes(1);
    expect(api.events).toHaveBeenCalledTimes(1);
    vi.mocked(authToken.get).mockReset();
    vi.mocked(authToken.clear).mockReset();
  });
});

describe('App virtual account notifications', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    sessionStorage.clear();
    vi.mocked(api.me).mockResolvedValue({ userId: 'U-1', customerId: 'C-1', roles: ['CUSTOMER'] } as never);
    vi.mocked(api.events).mockResolvedValue({
      content: [], totalElements: 0, totalPages: 0, number: 0, size: 24, first: true, last: true
    } as never);
    vi.mocked(api.listWishlist).mockResolvedValue([]);
    vi.mocked(api.markNotificationRead).mockResolvedValue({} as never);
  });

  async function openNotification(aggregateType: string, aggregateId: string, title: string) {
    vi.mocked(api.notificationInbox).mockResolvedValue({ unreadCount: 1, notifications: [{
      notificationId: 'NTF-1', notificationType: aggregateType, title, message: title, aggregateType, aggregateId,
      read: false, createdAt: '2026-12-22T00:00:00'
    }] } as never);
    render(<App />);
    fireEvent.click(await screen.findByRole('button', { name: '거래 알림 1개' }));
    fireEvent.click(await screen.findByText(title, { selector: 'strong' }));
  }

  it('shows an issued account again from its notification', async () => {
    vi.mocked(api.tossIntentStatus).mockResolvedValue({ status: 'WAITING_FOR_DEPOSIT', terminal: false,
      payment: { virtualAccountBank: '신한은행', virtualAccountNumber: '4192837' } } as never);

    await openNotification('TOSS_PAYMENT_INTENT', 'I-1', '입금 계좌가 발급되었습니다');

    expect(await screen.findByText('4192837')).toBeInTheDocument();
    expect(api.tossIntentStatus).toHaveBeenCalledWith('I-1');
  });

  it('opens the refund account form from its notification', async () => {
    await openNotification('REFUND_ACCOUNT', 'ORD-1', '환불 계좌를 확인해 주세요');

    expect(await screen.findByRole('heading', { name: '환불 계좌 입력' })).toBeInTheDocument();
    expect(screen.getByText(/ORD-1/)).toBeInTheDocument();
  });
});

describe('App booking administration', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.events).mockResolvedValue({
      content: [], totalElements: 0, totalPages: 0, number: 0, size: 24, first: true, last: true
    } as never);
    vi.mocked(api.listWishlist).mockResolvedValue([]);
    vi.mocked(api.notificationInbox).mockResolvedValue({ unreadCount: 0, notifications: [] } as never);
    vi.mocked(api.bookingCancellationSummary).mockResolvedValue({ awaitingApproval: 2 });
    vi.mocked(api.cancelledBookings).mockResolvedValue({ items: [] });
  });

  it('tells an administrator how many cancellations wait and opens them', async () => {
    vi.mocked(api.me).mockResolvedValue({ userId: 'U-1', customerId: 'C-1', roles: ['ADMIN'] } as never);
    render(<App />);

    fireEvent.click(await screen.findByRole('button', { name: '예약 관리, 승인할 취소 2건' }));

    expect(await screen.findByRole('heading', { name: '예약 관리' })).toBeInTheDocument();
    expect(await screen.findByText('승인을 기다리는 취소 요청이 없습니다')).toBeInTheDocument();
  });

  it('offers a booking manager the booking screen without the marketplace operations', async () => {
    vi.mocked(api.me).mockResolvedValue({ userId: 'U-1', customerId: 'C-1', roles: ['BOOKING_MANAGER'] } as never);
    render(<App />);

    fireEvent.click(await screen.findByRole('button', { name: '예약 관리, 승인할 취소 2건' }));

    expect(await screen.findByRole('heading', { name: '예약 관리' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /운영 관리/ })).not.toBeInTheDocument();
  });

  it('shows only the booking screen to a manager of another merchant', async () => {
    vi.mocked(api.me).mockResolvedValue({
      userId: 'U-1', customerId: 'C-1', roles: ['BOOKING_MANAGER', 'ADMIN'],
      merchant: { tenantId: 'clay-studio', name: '흙공방', status: 'ACTIVE', createdAt: '2027-01-01T00:00:00Z' }
    } as never);
    vi.mocked(api.adminBookings).mockResolvedValue({ items: [] });
    render(<App />);

    expect(await screen.findByRole('heading', { name: '예약 관리' })).toBeInTheDocument();
    expect(screen.getByText('흙공방')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /사업자|상품 판매|운영 관리|마켓으로/ })).not.toBeInTheDocument();
    expect(await screen.findByRole('button', { name: '취소 요청 2' })).toBeInTheDocument();
    for (const call of [api.events, api.listWishlist, api.notificationInbox]) expect(call).not.toHaveBeenCalled();

    vi.mocked(api.me).mockRejectedValue(new ApiError('Authentication required', 401));
    fireEvent.click(screen.getByRole('button', { name: '로그아웃' }));
    expect(await screen.findByRole('heading', { name: '마켓플레이스' })).toBeInTheDocument();
    expect(authToken.clear).toHaveBeenCalled();
    expect(api.events).toHaveBeenCalled();
  });

  it('drops a login that may not use this service and opens the public marketplace', async () => {
    let token: string | undefined = 'manager-of-a-suspended-merchant';
    vi.mocked(authToken.get).mockImplementation(() => token);
    vi.mocked(authToken.clear).mockImplementation(() => { token = undefined; });
    vi.mocked(api.me).mockRejectedValue(new ApiError('Tenant ownership mismatch.', 403));
    render(<App />);

    expect(await screen.findByText('이 계정으로는 이용할 수 없습니다. 서비스 운영자에게 문의해 주세요.')).toBeInTheDocument();
    expect(await screen.findByRole('heading', { name: '마켓플레이스' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '로그인' })).toBeInTheDocument();
    expect(token).toBeUndefined();
  });

  it('does not offer it to or ask about it for other members', async () => {
    vi.mocked(api.me).mockResolvedValue({ userId: 'U-1', customerId: 'C-1', roles: ['CUSTOMER'] } as never);
    render(<App />);

    expect(await screen.findByRole('button', { name: /상품 판매/ })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /예약 관리/ })).not.toBeInTheDocument();
    expect(api.bookingCancellationSummary).not.toHaveBeenCalled();
  });
});
