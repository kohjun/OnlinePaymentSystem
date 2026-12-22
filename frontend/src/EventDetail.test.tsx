import { act, fireEvent, render, screen, waitFor } from '@testing-library/react';
import { axe } from 'vitest-axe';
import { afterEach, describe, expect, it, vi, beforeEach } from 'vitest';
import { EventDetail } from './EventDetail';
import { api } from './api';
import type { Identity, MarketplaceEvent } from './types';

vi.mock('./api', () => ({
  ApiError: class extends Error {},
  api: {
    listSellerReviews: vi.fn(),
    publicListingImages: vi.fn(),
    reportListing: vi.fn(),
    addresses: vi.fn(),
    createIntent: vi.fn(),
    auctionStatus: vi.fn(),
    auctionMe: vi.fn(),
    raffleStatus: vi.fn(),
    paymentConfig: vi.fn(),
    joinQueue: vi.fn(),
    queueStatus: vi.fn(),
    ticketSeats: vi.fn(),
    createCheckoutIntent: vi.fn()
  },
  openTossPayment: vi.fn()
}));

const event: MarketplaceEvent = {
  saleEventId: 'EVT-1',
  listingId: 'LIST-1',
  sellerId: 'SELLER-1',
  sellerName: '검증 판매자',
  sellerVerificationStatus: 'VERIFIED',
  productId: 'PROD-1',
  title: '한정판 스니커즈',
  description: '상품 설명',
  digitalTicket: false,
  saleType: 'FIXED_PRICE',
  status: 'LIVE',
  price: 239000,
  currency: 'KRW',
  totalQuantity: 10,
  availableQuantity: 7
};

const identity: Identity = { customerId: 'CUST-1', userId: 'USER-1', roles: ['CUSTOMER'] } as Identity;

function renderDetail() {
  return render(
    <EventDetail event={event} identity={identity} onClose={vi.fn()} onRequireAuthentication={vi.fn()} notify={vi.fn()} />
  );
}

describe('EventDetail seller reputation', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.publicListingImages).mockResolvedValue([] as never);
    vi.mocked(api.paymentConfig).mockResolvedValue({});
  });

  it('shows the seller rating so a buyer can judge before paying', async () => {
    vi.mocked(api.listSellerReviews).mockResolvedValue([
      { reviewId: 'REV-1', marketplaceOrderId: 'MORD-1', reviewerCustomerId: 'CUST-9', targetSellerId: 'SELLER-1', rating: 5, comment: '배송이 빨랐습니다.' },
      { reviewId: 'REV-2', marketplaceOrderId: 'MORD-2', reviewerCustomerId: 'CUST-8', targetSellerId: 'SELLER-1', rating: 4 }
    ] as never);

    const { container } = renderDetail();

    expect(await screen.findByRole('heading', { name: '판매자 평가' })).toBeInTheDocument();
    expect(await screen.findByText('4.5')).toBeInTheDocument();
    expect(screen.getByText(/구매자 평가 2건/)).toBeInTheDocument();
    expect(screen.getByText('배송이 빨랐습니다.')).toBeInTheDocument();
    expect(api.listSellerReviews).toHaveBeenCalledWith('SELLER-1');
    expect((await axe(container)).violations).toEqual([]);
  });

  it('states plainly that a seller has no reviews yet', async () => {
    vi.mocked(api.listSellerReviews).mockResolvedValue([] as never);

    renderDetail();

    expect(await screen.findByText('아직 등록된 구매자 평가가 없습니다.')).toBeInTheDocument();
  });

  it('keeps the purchase flow usable when the review lookup fails', async () => {
    vi.mocked(api.listSellerReviews).mockRejectedValue(new Error('reviews unavailable'));

    renderDetail();

    // 평판 조회 실패가 결제 동선을 막아서는 안 된다.
    expect(await screen.findByText('아직 등록된 구매자 평가가 없습니다.')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: /Toss로 안전하게 결제/ })).toBeEnabled();
  });

  it('submits a listing report through the report dialog', async () => {
    vi.mocked(api.listSellerReviews).mockResolvedValue([] as never);
    vi.mocked(api.reportListing).mockResolvedValue({} as never);

    renderDetail();

    fireEvent.click(await screen.findByRole('button', { name: /상품 신고/ }));

    await waitFor(() => expect(screen.getByRole('dialog')).toBeInTheDocument());
  });

  it('lets guests inspect the product and asks them to sign in only when purchasing', async () => {
    vi.mocked(api.listSellerReviews).mockResolvedValue([] as never);
    const requireAuthentication = vi.fn();
    const notify = vi.fn();

    render(<EventDetail event={event} onClose={vi.fn()}
      onRequireAuthentication={requireAuthentication} notify={notify} />);

    expect(await screen.findByRole('heading', { name: '한정판 스니커즈' })).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: /로그인 후 구매/ }));
    expect(requireAuthentication).toHaveBeenCalledOnce();
    expect(notify).toHaveBeenCalledWith('거래를 계속하려면 로그인해 주세요.', 'info');
  });
});

describe('EventDetail virtual account option', () => {
  const checkoutCases: [string, MarketplaceEvent][] = [
    ['fixed price', event],
    ['ticket', { ...event, digitalTicket: true }],
    ['auction winner', { ...event, saleType: 'AUCTION' }],
    ['raffle winner', { ...event, saleType: 'RAFFLE' }]
  ];

  beforeEach(() => {
    vi.clearAllMocks();
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} });
    vi.mocked(api.listSellerReviews).mockResolvedValue([] as never);
    vi.mocked(api.publicListingImages).mockResolvedValue([] as never);
    vi.mocked(api.addresses).mockResolvedValue([{ addressId: 'ADDR-1', defaultAddress: true }] as never);
    vi.mocked(api.createIntent).mockResolvedValue({ intentId: 'INT-1' } as never);
    vi.mocked(api.joinQueue).mockResolvedValue({ status: 'ACTIVE', rank: 0 } as never);
    vi.mocked(api.queueStatus).mockResolvedValue({ status: 'ACTIVE', rank: 0 } as never);
    vi.mocked(api.ticketSeats).mockResolvedValue({ availableCount: 0, heldCount: 0, soldCount: 0, seats: [] } as never);
    vi.mocked(api.auctionStatus).mockResolvedValue({
      closed: true, checkoutAvailable: true, highestBid: 239000, minNextBid: 240000, history: []
    } as never);
    vi.mocked(api.auctionMe).mockResolvedValue({ currentUserWinning: true } as never);
    vi.mocked(api.raffleStatus).mockResolvedValue({
      drawn: true, winner: true, checkoutStatus: 'PENDING', entryCount: 1
    } as never);
  });

  afterEach(() => vi.unstubAllGlobals());

  function renderEvent(target: MarketplaceEvent) {
    return <EventDetail event={target} identity={identity} onClose={vi.fn()} onRequireAuthentication={vi.fn()} notify={vi.fn()} />;
  }

  it.each(checkoutCases)('hides it for %s until the server turns it on', async (_name, target) => {
    vi.mocked(api.paymentConfig).mockResolvedValue({});

    render(renderEvent(target));

    expect(await screen.findByRole('button', { name: /계좌이체/ })).toBeInTheDocument();
    await act(async () => undefined);
    expect(screen.queryByRole('button', { name: /가상계좌/ })).not.toBeInTheDocument();
  });

  it.each(checkoutCases)('shows it for %s when the server turns it on', async (_name, target) => {
    vi.mocked(api.paymentConfig).mockResolvedValue({ virtualAccountEnabled: true });

    render(renderEvent(target));

    expect(await screen.findByRole('button', { name: /가상계좌/ })).toBeInTheDocument();
  });

  it('drops an earlier selection when the setting can no longer be read', async () => {
    vi.mocked(api.paymentConfig).mockResolvedValueOnce({ virtualAccountEnabled: true });
    const view = render(renderEvent(event));
    fireEvent.click(await screen.findByRole('button', { name: /가상계좌/ }));

    vi.mocked(api.paymentConfig).mockRejectedValueOnce(new Error('config unavailable'));
    view.rerender(renderEvent({ ...event, saleEventId: 'EVT-2' }));

    await waitFor(() => expect(screen.queryByRole('button', { name: /가상계좌/ })).not.toBeInTheDocument());
    expect(screen.getByRole('button', { name: /신용·체크카드/ })).toHaveAttribute('aria-pressed', 'true');

    fireEvent.click(screen.getByRole('button', { name: /Toss로 안전하게 결제/ }));
    await waitFor(() => expect(api.createIntent).toHaveBeenCalledWith(
      'EVT-2', 'DIRECT', 239000, expect.objectContaining({ paymentMethod: 'CREDIT_CARD' })));
  });
});
