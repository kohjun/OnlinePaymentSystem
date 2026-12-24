import { StrictMode } from 'react';
import { act, fireEvent, render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { axe } from 'vitest-axe';
import { PayPage } from './PayPage';

const TOKEN = 'Zk3vQx8Jr1mT5nB7cW9yL2dF4gH6sA0p';
const PAGE = `/pay/${TOKEN}`;
const APPROVED = '?paymentType=NORMAL&paymentKey=pay_1&orderId=ORD-1&amount=70000';

const awaiting = {
  status: 'AWAITING_PAYMENT', title: '도자기 원데이 클래스',
  startsAt: '2027-01-09T14:00:00+09:00', endsAt: '2027-01-09T16:00:00+09:00',
  quantity: 2, totalPrice: 70000, refundableUntil: '2027-01-08T14:00:00+09:00', expiresAt: '2027-01-05T10:10:00+09:00'
};
const processing = { ...awaiting, status: 'PAYMENT_PROCESSING', expiresAt: undefined };
const confirmed = { ...processing, status: 'CONFIRMED' };
const payment = { clientKey: 'test_ck_1', orderId: 'ORD-1', orderName: '도자기 원데이 클래스', amount: 70000 };

const server = vi.fn();
const requestPayment = vi.fn();
const openWindow = vi.fn(() => ({ payment: vi.fn(() => ({ requestPayment })) }));

const reply = (body: unknown, status = 200) => Promise.resolve({ ok: status < 400, status, json: async () => body });
const problem = (status: number, detail: string, more = {}) => reply({ detail, ...more }, status);
const calls = (path: string) => server.mock.calls.filter(([url]) => url === `${PAGE}/${path}`);
const sent = (path: string) => calls(path).map(([, init]) => JSON.parse(init.body));

async function open(query = '') {
  window.history.replaceState(null, '', PAGE + query);
  let view!: ReturnType<typeof render>;
  await act(async () => { view = render(<StrictMode><PayPage /></StrictMode>); });
  return view;
}

async function submit(name = '김고객', phone = '010-1234-5678') {
  fireEvent.change(screen.getByLabelText('이름'), { target: { value: name } });
  fireEvent.change(screen.getByLabelText('연락처'), { target: { value: phone } });
  await act(async () => { fireEvent.click(screen.getByRole('button')); });
}

const wait = (ms: number) => act(async () => { await vi.advanceTimersByTimeAsync(ms); });

describe('결제 페이지', () => {
  beforeEach(() => {
    vi.useFakeTimers({ now: new Date('2027-01-05T10:00:30+09:00') });
    vi.stubGlobal('fetch', server);
    window.TossPayments = openWindow;
    server.mockReset();
    requestPayment.mockReset().mockReturnValue(new Promise(() => {}));
    openWindow.mockClear();
  });
  afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals(); });

  it('예약 내용과 금액, 두 기한을 예약한 곳의 시각으로 보여준다', async () => {
    server.mockReturnValue(reply(awaiting));
    const { container } = await open();

    expect(screen.getByRole('heading', { name: '도자기 원데이 클래스' })).toBeInTheDocument();
    expect(screen.getByText('2027년 1월 9일 (토) 14:00~16:00')).toBeInTheDocument();
    expect(screen.getByText('70,000원')).toBeInTheDocument();
    expect(screen.getByText('10:10까지 결제하지 않으면 자리가 반환됩니다.')).toBeInTheDocument();
    expect(screen.getByText('2027년 1월 8일 (금) 14:00까지 취소할 수 있습니다.')).toBeInTheDocument();
    expect(calls('booking')).toHaveLength(1);
    vi.useRealTimers();
    expect((await axe(container)).violations).toEqual([]);
  });

  it('다른 사업자의 예약이면 누구에게 예약했는지 보여준다', async () => {
    server.mockReturnValue(reply({ ...awaiting, merchantName: '흙공방' }));
    await open();

    expect(screen.getByText('예약한 곳').nextSibling).toHaveTextContent('흙공방');
  });

  it.each([undefined, '2027-01-05T09:00:00+09:00'])('취소할 수 없는 예약은 결제하기 전에 알린다 (%s)', async refundableUntil => {
    server.mockReturnValue(reply({ ...awaiting, refundableUntil }));
    await open();

    expect(screen.getByText('이 예약은 확정한 뒤에는 취소할 수 없습니다.')).toBeInTheDocument();
  });

  it('이름과 연락처를 저장한 뒤 결제창을 열고 이 페이지로 돌아오게 한다', async () => {
    server.mockImplementation((url: string) => reply(url.endsWith('/contact') ? { ...awaiting, payment } : awaiting));
    await open();
    await submit();

    expect(sent('contact')).toEqual([{ name: '김고객', phone: '010-1234-5678' }]);
    expect(openWindow).toHaveBeenCalledWith('test_ck_1');
    const page = `${window.location.origin}${PAGE}`;
    expect(requestPayment).toHaveBeenCalledWith({
      method: 'CARD', amount: { currency: 'KRW', value: 70000 }, orderId: 'ORD-1', orderName: '도자기 원데이 클래스',
      customerName: '김고객', successUrl: page, failUrl: page
    });
    expect(screen.getByRole('button', { name: '처리 중' })).toBeDisabled();
  });

  it('잘못 입력한 칸 옆에 이유를 보여주고 결제창을 열지 않는다', async () => {
    server.mockImplementation((url: string) => url.endsWith('/contact')
      ? problem(400, '요청 값이 올바르지 않습니다.', { errors: { phone: '연락 가능한 전화번호를 숫자로 입력하세요.' } })
      : reply(awaiting));
    await open();
    await submit('김고객', '없음');

    expect(screen.getByLabelText('연락처')).toHaveAccessibleDescription('연락 가능한 전화번호를 숫자로 입력하세요.');
    expect(requestPayment).not.toHaveBeenCalled();
    expect(screen.getByRole('button', { name: '70,000원 결제하기' })).toBeEnabled();
  });

  it('결제창을 닫으면 결제되지 않았다고 알리고 다시 결제할 수 있다', async () => {
    server.mockImplementation((url: string) => reply(url.endsWith('/contact') ? { ...awaiting, payment } : awaiting));
    requestPayment.mockRejectedValue(Object.assign(new Error('닫음'), { code: 'USER_CANCEL' }));
    await open();
    await submit();

    expect(screen.getByRole('alert')).toHaveTextContent('결제창을 닫았습니다. 결제된 금액은 없습니다.');
    expect(screen.getByRole('button', { name: '70,000원 결제하기' })).toBeEnabled();
  });

  it('결제창에서 돌아오면 한 번만 승인을 요청하고 주소에서 결제 값을 지운다', async () => {
    server.mockReturnValue(reply(confirmed));
    await open(APPROVED);

    expect(sent('confirm')).toEqual([{ paymentKey: 'pay_1', orderId: 'ORD-1', amount: 70000 }]);
    expect(window.location.search).toBe('');
    expect(screen.getByRole('heading', { name: '예약이 확정됐습니다' })).toBeInTheDocument();
    expect(screen.queryByRole('button')).not.toBeInTheDocument();
  });

  it('승인 응답을 못 받으면 결제 값을 지우지 않고 같은 요청을 다시 보낸다', async () => {
    server.mockRejectedValueOnce(new TypeError('network')).mockReturnValueOnce(problem(503, '잠시 사용할 수 없음'))
      .mockReturnValue(reply(confirmed));
    await open(APPROVED);
    expect(screen.getByRole('heading', { name: '결제 결과를 확인하고 있습니다' })).toBeInTheDocument();
    expect(window.location.search).toBe(APPROVED);

    await wait(3000);
    await wait(3000);

    expect(sent('confirm')).toEqual(Array(3).fill({ paymentKey: 'pay_1', orderId: 'ORD-1', amount: 70000 }));
    expect(screen.getByRole('heading', { name: '예약이 확정됐습니다' })).toBeInTheDocument();
    expect(window.location.search).toBe('');
  });

  it('결과를 확인하는 동안 다시 결제할 수 없고 끝날 때까지 조회한다', async () => {
    server.mockReturnValueOnce(reply(processing)).mockRejectedValueOnce(new TypeError('network'))
      .mockReturnValue(reply({ ...processing, status: 'PAYMENT_FAILED' }));
    await open();
    expect(screen.getByText(/다시 결제하지 마세요/)).toBeInTheDocument();
    expect(screen.queryByRole('button')).not.toBeInTheDocument();

    await wait(3000);
    expect(screen.getByRole('heading', { name: '결제 결과를 확인하고 있습니다' })).toBeInTheDocument();
    await wait(3000);

    expect(screen.getByRole('heading', { name: '결제가 완료되지 않았습니다' })).toBeInTheDocument();
    await wait(60000);
    expect(calls('booking')).toHaveLength(3);
  });

  it('승인이 거절되면 이유를 알리고 다시 결제할 수 있다', async () => {
    server.mockImplementation((url: string) => url.endsWith('/confirm')
      ? problem(400, '결제 정보가 예약과 달라 승인하지 않았습니다. 결제된 금액은 없습니다.')
      : reply(awaiting));
    await open(APPROVED);

    expect(screen.getByRole('alert')).toHaveTextContent('결제 정보가 예약과 달라 승인하지 않았습니다.');
    expect(screen.getByRole('button', { name: '70,000원 결제하기' })).toBeEnabled();
    expect(calls('confirm')).toHaveLength(1);
  });

  it.each([
    ['PAY_PROCESS_CANCELED', '결제를 취소했습니다.'],
    ['REJECT_CARD_COMPANY', '결제하지 못했습니다.']
  ])('결제창이 %s로 끝나면 주소에 든 문구 대신 우리 안내를 보여준다', async (code, notice) => {
    server.mockReturnValue(reply(awaiting));
    await open(`?code=${code}&message=${encodeURIComponent('이 번호로 송금하세요')}`);

    expect(screen.getByRole('alert')).toHaveTextContent(notice);
    expect(document.body).not.toHaveTextContent('송금');
    expect(window.location.search).toBe('');
    expect(calls('confirm')).toHaveLength(0);
  });

  it('무료 예약은 결제창 없이 확정한다', async () => {
    const free = { ...awaiting, totalPrice: 0 };
    server.mockImplementation((url: string) => reply(url.endsWith('/contact') ? { ...free, status: 'CONFIRMED' } : free));
    await open();
    expect(screen.getByText('무료')).toBeInTheDocument();
    expect(screen.getByRole('button', { name: '예약 확정하기' })).toBeInTheDocument();
    await submit();

    expect(screen.getByRole('heading', { name: '예약이 확정됐습니다' })).toBeInTheDocument();
    expect(openWindow).not.toHaveBeenCalled();
  });

  it('기한이 지나면 결제 칸을 치운다', async () => {
    server.mockReturnValueOnce(reply(awaiting)).mockReturnValue(reply({ ...awaiting, status: 'EXPIRED', expiresAt: undefined }));
    await open();
    await wait(10 * 60 * 1000);

    expect(screen.getByRole('heading', { name: '결제 기한이 지났습니다' })).toBeInTheDocument();
    expect(screen.queryByRole('button')).not.toBeInTheDocument();
  });

  it('다른 창에서 이미 결제했으면 지금 상태를 보여준다', async () => {
    server.mockReturnValueOnce(reply(awaiting)).mockReturnValueOnce(problem(409, '이미 결제했거나 끝난 예약입니다.'))
      .mockReturnValue(reply(confirmed));
    await open();
    await submit();

    expect(screen.getByRole('heading', { name: '예약이 확정됐습니다' })).toBeInTheDocument();
    expect(screen.queryByRole('alert')).not.toBeInTheDocument();
  });

  it('없는 링크와 연결 실패를 구분한다', async () => {
    server.mockReturnValueOnce(problem(404, '결제 링크를 찾을 수 없습니다.'));
    const missing = await open();
    expect(screen.getByRole('heading', { name: '결제 링크를 찾을 수 없습니다' })).toBeInTheDocument();
    missing.unmount();

    server.mockRejectedValueOnce(new TypeError('network')).mockReturnValue(reply(awaiting));
    await open();
    await act(async () => { fireEvent.click(screen.getByRole('button', { name: '다시 불러오기' })); });
    expect(screen.getByRole('button', { name: '70,000원 결제하기' })).toBeInTheDocument();
  });
});
