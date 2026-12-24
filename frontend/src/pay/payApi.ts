export type PayStatus = 'HELD' | 'AWAITING_PAYMENT' | 'PAYMENT_PROCESSING' | 'CONFIRMED'
  | 'PAYMENT_FAILED' | 'EXPIRED' | 'RELEASED' | 'CANCELLED';

/** 시각은 모두 예약한 시간의 시간대 오프셋을 붙인 값이다. */
export interface PayBooking {
  status: PayStatus;
  /** 다른 사업자의 예약일 때만 있다. */
  merchantName?: string;
  title: string;
  startsAt: string;
  endsAt: string;
  quantity: number;
  totalPrice: number;
  refundableUntil?: string;
  expiresAt?: string;
  /** 이름과 연락처를 저장한 응답에만 있다. 무료 예약에는 없다. */
  payment?: PaymentWindow;
}

export interface PaymentWindow {
  clientKey: string;
  orderId: string;
  orderName: string;
  amount: number;
}

/** 토스가 성공 주소에 붙여 돌려준 값. */
export interface ApprovedPayment {
  paymentKey: string;
  orderId: string;
  amount: number;
}

/** status가 0이면 서버에 닿지 못했거나 응답을 받지 못했다. */
export class PayError extends Error {
  constructor(message: string, readonly status: number, readonly fields: Record<string, string> = {}) {
    super(message);
  }

  /** 서버가 처리했는지 알 수 없다. 같은 요청을 다시 보내야 한다. */
  get uncertain() {
    return this.status === 0 || this.status >= 500;
  }
}

async function request(token: string, path: string, body?: unknown): Promise<PayBooking> {
  let response: Response;
  try {
    response = await fetch(`/pay/${encodeURIComponent(token)}/${path}`, body === undefined ? { cache: 'no-store' } : {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(body)
    });
  } catch {
    throw new PayError('서버에 연결할 수 없습니다. 인터넷 연결을 확인해 주세요.', 0);
  }
  const payload = await response.json().catch(() => null);
  if (!response.ok || !payload) {
    throw new PayError(payload?.detail ?? '일시적인 문제가 생겼습니다. 잠시 뒤 다시 시도해 주세요.',
      response.ok ? 0 : response.status, payload?.errors ?? {});
  }
  return payload;
}

export const payApi = {
  booking: (token: string) => request(token, 'booking'),
  saveContact: (token: string, name: string, phone: string) => request(token, 'contact', { name, phone }),
  /** 여러 번 보내도 한 번만 승인된다. */
  confirm: (token: string, payment: ApprovedPayment) => request(token, 'confirm', payment)
};

/** 고객이 결제창을 닫으면 토스 SDK가 던지는 오류 코드. */
export const USER_CANCEL = 'USER_CANCEL';

/** 성공하면 토스가 이 페이지로 돌려보내므로, 끝까지 기다려도 결과는 돌아오지 않는다. */
export async function openPaymentWindow(payment: PaymentWindow, pageUrl: string, customerName: string) {
  if (!window.TossPayments) {
    throw new PayError('결제창을 불러오지 못했습니다. 새로고침한 뒤 다시 시도해 주세요.', 0);
  }
  // 로그인하지 않은 고객이다. TossPayments.ANONYMOUS와 같은 값이다.
  await window.TossPayments(payment.clientKey).payment({ customerKey: 'ANONYMOUS' }).requestPayment({
    method: 'CARD',
    amount: { currency: 'KRW', value: payment.amount },
    orderId: payment.orderId,
    orderName: payment.orderName,
    customerName,
    successUrl: pageUrl,
    failUrl: pageUrl
  });
}
