import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import { axe } from 'vitest-axe';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { Orders } from './App';
import { openTossPayment } from './api';
import { RefundAccountCorrection, refundAccountError } from './RefundAccount';
import type { MarketplaceOrder, TossIntent } from './types';

const updateRefundAccount = vi.hoisted(() => vi.fn());
vi.mock('./api', async importOriginal => {
  const original = await importOriginal<typeof import('./api')>();
  return { ...original, api: { ...original.api, updateRefundAccount } };
});

const account = { bankCode: '088', accountNumber: '1002003004005', holderName: '김구매' };
const order = {
  marketplaceOrderId: 'MORD-1', orderId: 'ORD-1', saleEventId: 'EVT-1', listingId: 'LST-1', sellerId: 'S-1', productId: 'P-1',
  quantity: 1, amount: 50000, currency: 'KRW', status: 'PAID', fulfillmentStatus: 'READY_TO_FULFILL',
  saleSourceType: 'DIRECT', createdAt: '2026-12-22T00:00:00',
} as unknown as MarketplaceOrder;

describe('Virtual account refunds', () => {
  beforeEach(() => vi.clearAllMocks());

  it.each([
    [{ ...account, bankCode: '' }, '은행'],
    [{ ...account, accountNumber: '12345' }, '계좌번호'],
    [{ ...account, accountNumber: '1'.repeat(21) }, '계좌번호'],
    [{ ...account, holderName: ' ' }, '예금주명'],
  ])('rejects an incomplete refund account %#', (value, message) => {
    expect(refundAccountError(value)).toContain(message);
  });

  it('accepts a complete refund account', () => expect(refundAccountError(account)).toBeUndefined());

  it('resumes a refund with the corrected account and keeps the form open when it fails', async () => {
    const close = vi.fn();
    const notify = vi.fn();
    updateRefundAccount.mockRejectedValueOnce(new Error('환불이 이미 진행 중입니다.')).mockResolvedValueOnce({});
    const { container } = render(<RefundAccountCorrection orderId="ORD-1" close={close} notify={notify} />);
    expect((await axe(container)).violations).toEqual([]);

    fireEvent.click(screen.getByRole('button', { name: /계좌 저장하고 환불받기/ }));
    expect(updateRefundAccount).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText('은행'), { target: { value: account.bankCode } });
    fireEvent.change(screen.getByLabelText('계좌번호'), { target: { value: account.accountNumber } });
    fireEvent.change(screen.getByLabelText('예금주'), { target: { value: account.holderName } });
    fireEvent.click(screen.getByRole('button', { name: /계좌 저장하고 환불받기/ }));
    await waitFor(() => expect(notify).toHaveBeenLastCalledWith('환불이 이미 진행 중입니다.', 'error'));
    expect(close).not.toHaveBeenCalled();

    fireEvent.click(screen.getByRole('button', { name: /계좌 저장하고 환불받기/ }));
    await waitFor(() => expect(close).toHaveBeenCalledOnce());
    expect(updateRefundAccount).toHaveBeenLastCalledWith('ORD-1', account);
  });

  it('shows a stopped refund and a reversed deposit in the order list', () => {
    const openRefundAccount = vi.fn();
    render(<Orders orders={[{ ...order, refundAccountRequired: true }, { ...order, marketplaceOrderId: 'MORD-2', depositReversed: true }]}
      close={vi.fn()} notify={vi.fn()} refresh={vi.fn()} openRefundAccount={openRefundAccount} />);

    expect(screen.getByText(/입금이 취소되어 배송을 멈췄습니다/)).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: '환불 계좌 입력' }));
    expect(openRefundAccount).toHaveBeenCalledWith('ORD-1');
  });

  it('opens the Toss window with the due date the server accepts', async () => {
    const requestPayment = vi.fn().mockResolvedValue(undefined);
    vi.stubGlobal('TossPayments', () => ({ payment: () => ({ requestPayment }) }));
    await openTossPayment({
      intentId: 'I-1', orderId: 'ORD-1', orderName: '레고', amount: 50000, currency: 'KRW', customerKey: 'CK', clientKey: 'test_ck_1',
      successUrl: '/app/', failUrl: '/app/', paymentMethod: 'VIRTUAL_ACCOUNT', virtualAccountValidHours: 6,
    } as unknown as TossIntent, '김구매');
    expect(requestPayment).toHaveBeenCalledWith(expect.objectContaining({
      method: 'VIRTUAL_ACCOUNT', virtualAccount: expect.objectContaining({ validHours: 6 }),
    }));
    vi.unstubAllGlobals();
  });
});
