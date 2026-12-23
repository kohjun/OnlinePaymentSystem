import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { axe } from 'vitest-axe';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { EventDetail } from './EventDetail';
import { CheckoutRecovery } from './CheckoutRecovery';
import { SellerSettlements } from './SellerOperations';
import type { MarketplaceEvent } from './types';

const mockApi = vi.hoisted(() => ({
  listSellerReviews: vi.fn(),
  publicListingImages: vi.fn(),
  addresses: vi.fn(),
  paymentConfig: vi.fn(),
  createIntent: vi.fn(),
  confirmToss: vi.fn(),
  tossIntentStatus: vi.fn(),
  sellerPayoutAccount: vi.fn(),
  sellerPayouts: vi.fn(),
  sellerStatements: vi.fn(),
  sandboxStatus: vi.fn(),
  releaseSellerPayout: vi.fn(),
  generateSellerStatement: vi.fn(),
  syncSellerPayoutAccount: vi.fn(),
  submitSellerPayoutAccount: vi.fn(),
  sandboxApproveSellerKyc: vi.fn(),
  sandboxSettlePayout: vi.fn(),
}));

const mockOpenToss = vi.hoisted(() => vi.fn());

vi.mock('./api', () => ({
  ApiError: class extends Error { constructor(message: string) { super(message); } },
  api: mockApi,
  openTossPayment: mockOpenToss,
}));

describe('Real payment method, virtual account recovery, and structured settlement UI', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    sessionStorage.clear();
  });

  it('requires a refund account for VIRTUAL_ACCOUNT and forwards it with the choice to createIntent and openTossPayment', async () => {
    mockApi.listSellerReviews.mockResolvedValue([]);
    mockApi.publicListingImages.mockResolvedValue([]);
    mockApi.paymentConfig.mockResolvedValue({ virtualAccountEnabled: true });
    mockApi.addresses.mockResolvedValue([{ addressId: 'ADDR-1', recipientName: '김구매', contactPhone: '010-1234-5678', addressLine1: '서울시 강남구', defaultAddress: true }]);
    mockApi.createIntent.mockResolvedValue({
      intentId: 'INT-VA',
      orderId: 'ORD-VA',
      orderName: '레고 한정판',
      amount: 50000,
      currency: 'KRW',
      customerKey: 'CK-1',
      clientKey: 'test_ck_123',
      successUrl: '/app/?tossResult=success',
      failUrl: '/app/?tossResult=fail',
      paymentMethod: 'VIRTUAL_ACCOUNT',
    });
    mockOpenToss.mockResolvedValue(undefined);

    const event: MarketplaceEvent = {
      saleEventId: 'EVT-VA',
      listingId: 'LST-VA',
      sellerId: 'SELLER-1',
      sellerName: '에브리상점',
      sellerVerificationStatus: 'VERIFIED',
      productId: 'PRD-1',
      title: '레고 한정판',
      description: '새상품',
      digitalTicket: false,
      saleType: 'FIXED_PRICE',
      status: 'LIVE',
      price: 50000,
      currency: 'KRW',
      totalQuantity: 5,
      availableQuantity: 5,
    };

    const notify = vi.fn();
    const { container } = render(
      <EventDetail
        event={event}
        identity={{ userId: 'U1', customerId: 'C1', roles: ['CUSTOMER'], buyerProfile: { displayName: '김구매' } }}
        onClose={() => undefined}
        onRequireAuthentication={() => undefined}
        notify={notify}
      />
    );

    const vaButton = await screen.findByRole('button', { name: /가상계좌/ });
    fireEvent.click(vaButton);
    expect(vaButton).toHaveAttribute('aria-pressed', 'true');

    // 입금한 뒤에는 돌려보낼 계좌 없이 취소할 수 없으므로 계좌를 받기 전에는 결제를 시작하지 않는다.
    fireEvent.click(screen.getByRole('button', { name: /Toss로 안전하게 결제/ }));
    await waitFor(() => expect(notify).toHaveBeenCalledWith(expect.stringContaining('환불받을 은행'), 'error'));
    expect(mockApi.createIntent).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText('은행'), { target: { value: '088' } });
    fireEvent.change(screen.getByLabelText('계좌번호'), { target: { value: '100-2003-004005' } });
    fireEvent.change(screen.getByLabelText('예금주'), { target: { value: '김구매' } });
    fireEvent.click(screen.getByRole('button', { name: /Toss로 안전하게 결제/ }));
    await waitFor(() => expect(mockApi.createIntent).toHaveBeenCalledWith(
      'EVT-VA',
      'DIRECT',
      50000,
      expect.objectContaining({
        paymentMethod: 'VIRTUAL_ACCOUNT',
        shippingAddressId: 'ADDR-1',
        refundAccount: { bankCode: '088', accountNumber: '1002003004005', holderName: '김구매' },
      })
    ));
    expect(mockOpenToss).toHaveBeenCalledWith(expect.anything(), '김구매', 'VIRTUAL_ACCOUNT');
    expect((await axe(container)).violations).toEqual([]);
  });

  it('displays issued virtual account details during WAITING_FOR_DEPOSIT recovery', async () => {
    sessionStorage.setItem('everysale.pendingCheckout:CUST-VA', 'INT-VA-1');
    mockApi.tossIntentStatus.mockResolvedValue({
      status: 'WAITING_FOR_DEPOSIT',
      phase: 'WAITING_FOR_DEPOSIT',
      terminal: false,
      retryAfterSeconds: 10,
      payment: {
        amount: 50000,
        currency: 'KRW',
        virtualAccountBank: '신한은행',
        virtualAccountNumber: '419283710293',
        depositorName: '홍길동',
        virtualAccountDueDate: '2026-11-18T14:00:00Z',
      },
    });

    const { container } = render(<CheckoutRecovery customerId="CUST-VA" />);
    expect(await screen.findByText(/가상계좌가 발급되었습니다/)).toBeInTheDocument();
    expect(screen.getByText('신한은행')).toBeInTheDocument();
    expect(screen.getByText('419283710293')).toBeInTheDocument();
    expect((await axe(container)).violations).toEqual([]);
  });

  it('renders fee breakdown, Toss KYC badge, async transfer tracking, and settlement statement in SellerSettlements', async () => {
    mockApi.sellerPayoutAccount.mockResolvedValue({
      payoutAccountId: 'PA-1',
      sellerId: 'SELLER-1',
      accountRef: 'tok_088_1',
      bankCode: '088',
      bankName: '신한은행',
      accountHolderName: '김판매',
      accountLast4: '9012',
      businessType: 'INDIVIDUAL_BUSINESS',
      providerSellerId: 'ts_sbx_1',
      providerSellerStatus: 'APPROVED',
      status: 'VERIFIED',
    });
    mockApi.sellerPayouts.mockResolvedValue([{
      payoutId: 'PO-1',
      sellerId: 'SELLER-1',
      sourceType: 'MARKETPLACE_ORDER',
      sourceId: 'MORD-1',
      paymentMethod: 'CREDIT_CARD',
      grossAmount: 100000,
      pgFee: 3200,
      platformFee: 10000,
      feeVat: 1320,
      netAmount: 85480,
      scheduledPayoutDate: '2026-11-17',
      status: 'READY_FOR_RELEASE',
      transferStatus: 'PROCESSING',
      providerTransferId: 'tp_sbx_1',
      createdAt: '2026-11-16T01:00:00Z',
    }]);
    mockApi.sellerStatements.mockResolvedValue([{
      statementId: 'STMT-1',
      sellerId: 'SELLER-1',
      periodStart: '2026-11-01',
      periodEnd: '2026-11-30',
      payoutCount: 1,
      grossAmount: 100000,
      pgFeeAmount: 3200,
      platformFeeAmount: 10000,
      feeVatAmount: 1320,
      netAmount: 85480,
      currency: 'KRW',
      status: 'PAID',
      createdAt: '2026-11-16T02:00:00Z',
    }]);
    mockApi.sandboxStatus.mockResolvedValue({ enabled: true, provider: 'TOSS_PAYOUTS_SANDBOX', jweMode: 'dir/A256GCM' });

    const { container } = render(<SellerSettlements sellerId="SELLER-1" notify={() => undefined} />);
    expect(await screen.findByText(/Toss 지급대행 승인 완료/)).toBeInTheDocument();
    expect(screen.getByText(/tp_sbx_1/)).toBeInTheDocument();
    expect(screen.getByText(/STMT-1/)).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '입금완료 시뮬' })).toBeInTheDocument();
    expect((await axe(container)).violations).toEqual([]);
  });

  it('leaves a rejected transfer to the operator instead of offering the seller another request', async () => {
    mockApi.sellerPayoutAccount.mockResolvedValue({
      payoutAccountId: 'PA-1',
      sellerId: 'SELLER-1',
      accountRef: 'tok_088_1',
      bankCode: '088',
      bankName: '신한은행',
      accountHolderName: '김판매',
      accountLast4: '9012',
      businessType: 'INDIVIDUAL',
      providerSellerId: 'ts_1',
      providerSellerStatus: 'APPROVED',
      status: 'VERIFIED',
    });
    const payout = {
      sellerId: 'SELLER-1',
      sourceType: 'MARKETPLACE_ORDER',
      sourceId: 'MORD-1',
      grossAmount: 100000,
      platformFee: 10000,
      netAmount: 85480,
      status: 'READY_FOR_RELEASE',
      createdAt: '2026-11-16T01:00:00Z',
    };
    mockApi.sellerPayouts.mockResolvedValue([
      { ...payout, payoutId: 'PO-REJECTED', transferStatus: 'FAILED' },
      { ...payout, payoutId: 'PO-UNKNOWN', transferStatus: 'UNKNOWN' },
      { ...payout, payoutId: 'PO-NEW' },
    ]);
    mockApi.sellerStatements.mockResolvedValue([]);
    mockApi.sandboxStatus.mockResolvedValue({ enabled: false });

    const { container } = render(<SellerSettlements sellerId="SELLER-1" notify={() => undefined} />);

    expect(await screen.findByText(/송금이 거절되어 운영자가 확인하고 있습니다/)).toBeInTheDocument();
    expect(screen.getByText(/송금 결과를 확인하고 있습니다/)).toBeInTheDocument();
    // 아직 보낸 적 없는 정산 한 건에만 요청 버튼이 남는다.
    expect(screen.getAllByRole('button', { name: '정산 지급 요청' })).toHaveLength(1);
    expect((await axe(container)).violations).toEqual([]);
  });

  it('opens the account form when a verified account cannot be registered without its number', async () => {
    mockApi.sellerPayoutAccount.mockResolvedValue({
      payoutAccountId: 'PA-1',
      sellerId: 'SELLER-1',
      accountRef: 'tok_088_1',
      bankCode: '088',
      bankName: '신한은행',
      accountHolderName: '김판매',
      accountLast4: '9012',
      businessType: 'INDIVIDUAL',
      providerSellerStatus: 'UNREGISTERED',
      status: 'VERIFIED',
    });
    mockApi.sellerPayouts.mockResolvedValue([]);
    mockApi.sellerStatements.mockResolvedValue([]);
    mockApi.sandboxStatus.mockResolvedValue({ enabled: false });
    mockApi.syncSellerPayoutAccount.mockRejectedValue(new Error('저장된 계좌번호를 확인할 수 없습니다. 판매자가 계좌번호를 다시 입력해야 합니다.'));
    const notify = vi.fn();

    render(<SellerSettlements sellerId="SELLER-1" notify={notify} />);
    fireEvent.click(await screen.findByRole('button', { name: 'KYC 동기화' }));

    expect(await screen.findByLabelText('계좌번호')).toHaveValue('');
    expect(notify).toHaveBeenCalledWith(expect.stringContaining('계좌번호를 다시 입력'), 'error');
  });
});
