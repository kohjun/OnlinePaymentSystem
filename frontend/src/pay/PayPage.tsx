import { FormEvent, ReactNode, useCallback, useEffect, useRef, useState } from 'react';
import { ApprovedPayment, openPaymentWindow, payApi, PayBooking, PayError, PayStatus, USER_CANCEL } from './payApi';
import { formatClock, formatPeriod, formatTime } from './slotTime';

const POLL_MS = 3000;

const HEADINGS: Record<PayStatus, string> = {
  HELD: '예약 결제',
  AWAITING_PAYMENT: '예약 결제',
  PAYMENT_PROCESSING: '결제 결과를 확인하고 있습니다',
  CONFIRMED: '예약이 확정됐습니다',
  PAYMENT_FAILED: '결제가 완료되지 않았습니다',
  EXPIRED: '결제 기한이 지났습니다',
  RELEASED: '취소된 예약입니다',
  CANCELLED: '취소된 예약입니다'
};

const GUIDES: Partial<Record<PayStatus, string>> = {
  PAYMENT_PROCESSING: '잠시만 기다려 주세요. 다시 결제하지 마세요. 이 화면을 닫아도 처리는 계속되고, 같은 링크로 결과를 볼 수 있습니다.',
  CONFIRMED: '예약한 시간에 맞춰 방문해 주세요. 변경이나 취소는 예약한 곳에 문의해 주세요.',
  PAYMENT_FAILED: '자리는 반환됐습니다. 빠져나간 금액이 있었다면 모두 환불됐습니다. 예약하려면 처음부터 다시 진행해 주세요.',
  EXPIRED: '자리가 반환됐고 결제된 금액은 없습니다. 예약하려면 처음부터 다시 진행해 주세요.',
  RELEASED: '결제하기 전에 취소됐고 결제된 금액은 없습니다.',
  CANCELLED: '결제한 금액이 있었다면 모두 환불됐습니다.'
};

function tokenFromPath() {
  return /^\/pay\/([A-Za-z0-9]+)\/?$/.exec(window.location.pathname)?.[1] ?? '';
}

/** 결제창에서 돌아온 주소에 붙은 값을 읽는다. 주소는 누구나 만들 수 있으므로 문구는 화면에 옮기지 않는다. */
function readReturn(): { approved?: ApprovedPayment; notice?: string } {
  const query = new URLSearchParams(window.location.search);
  const paymentKey = query.get('paymentKey');
  const orderId = query.get('orderId');
  if (paymentKey && orderId) {
    return { approved: { paymentKey, orderId, amount: Number(query.get('amount')) } };
  }
  if (query.has('code')) {
    return {
      notice: query.get('code') === 'PAY_PROCESS_CANCELED'
        ? '결제를 취소했습니다. 결제된 금액은 없습니다.'
        : '결제하지 못했습니다. 결제된 금액은 없습니다. 카드 정보를 확인하거나 다른 카드로 다시 시도해 주세요.'
    };
  }
  return {};
}

function clearReturn() {
  window.history.replaceState(null, '', window.location.pathname);
}

export function PayPage() {
  const [token] = useState(tokenFromPath);
  const [returned] = useState(readReturn);
  const [booking, setBooking] = useState<PayBooking | null>(null);
  const [confirming, setConfirming] = useState(Boolean(returned.approved));
  const [failure, setFailure] = useState<PayError | null>(null);
  const [notice, setNotice] = useState(returned.notice ?? '');
  const started = useRef(false);

  const refresh = useCallback(async () => {
    try {
      setBooking(await payApi.booking(token));
      setFailure(null);
    } catch (error) {
      setFailure(error as PayError);
    }
  }, [token]);

  /** 응답을 못 받으면 승인됐는지 알 수 없다. 서버가 한 번만 승인하므로 답을 받을 때까지 같은 요청을 보낸다. */
  const confirm = useCallback(async (payment: ApprovedPayment) => {
    try {
      setBooking(await payApi.confirm(token, payment));
    } catch (error) {
      if ((error as PayError).uncertain) {
        window.setTimeout(() => void confirm(payment), POLL_MS);
        return;
      }
      setNotice((error as PayError).message);
      await refresh();
    }
    clearReturn();
    setConfirming(false);
  }, [token, refresh]);

  useEffect(() => {
    if (started.current) return;
    started.current = true;
    if (returned.approved) {
      void confirm(returned.approved);
      return;
    }
    if (returned.notice) clearReturn();
    void refresh();
  }, [confirm, refresh, returned]);

  // 결제 결과가 나오거나 기한이 지나면 화면을 바꾼다.
  useEffect(() => {
    if (confirming || !booking) return;
    let wait: number;
    if (booking.status === 'PAYMENT_PROCESSING') {
      wait = POLL_MS;
    } else if (booking.status === 'AWAITING_PAYMENT' && booking.expiresAt) {
      wait = Math.max(new Date(booking.expiresAt).getTime() - Date.now() + 1000, POLL_MS);
    } else {
      return;
    }
    const timer = window.setTimeout(() => void refresh(), wait);
    return () => window.clearTimeout(timer);
    // failure가 바뀔 때도 다시 건다. 조회에 실패해도 확인을 멈추지 않는다.
  }, [booking, confirming, failure, refresh]);

  if (confirming) {
    return <Shell heading={HEADINGS.PAYMENT_PROCESSING} guide={GUIDES.PAYMENT_PROCESSING} busy />;
  }
  if (!booking) {
    if (!failure) return <Shell heading="예약을 불러오고 있습니다" busy />;
    return failure.status === 404
      ? <Shell heading="결제 링크를 찾을 수 없습니다" guide="주소가 잘리지 않았는지 확인하고, 링크를 다시 받아 주세요." />
      : <Shell heading="예약을 불러오지 못했습니다" guide={failure.message}>
          <button type="button" className="primary-button" onClick={() => void refresh()}>다시 불러오기</button>
        </Shell>;
  }

  const free = booking.totalPrice === 0;
  const payable = booking.status === 'AWAITING_PAYMENT';
  return (
    <Shell heading={payable && free ? '예약 확정' : HEADINGS[booking.status]} guide={GUIDES[booking.status]}
      busy={booking.status === 'PAYMENT_PROCESSING'}>
      <Summary booking={booking} />
      {payable && notice && <p className="pay-notice" role="alert">{notice}</p>}
      {payable && <ContactForm token={token} booking={booking} onNotice={setNotice} onBooking={setBooking} onStale={refresh} />}
    </Shell>
  );
}

function Shell({ heading, guide, busy, children }: { heading: string; guide?: string; busy?: boolean; children?: ReactNode }) {
  useEffect(() => { document.title = `${heading} | 에브리세일`; }, [heading]);
  return (
    <div className="pay-page">
      <header className="pay-brand">에브리세일</header>
      <main className="pay-card">
        <div role="status" aria-busy={busy || undefined}>
          {busy && <span className="pay-spinner spin" aria-hidden="true" />}
          <h1>{heading}</h1>
          {guide && <p>{guide}</p>}
        </div>
        {children}
      </main>
    </div>
  );
}

function Summary({ booking }: { booking: PayBooking }) {
  return (
    <section className="pay-summary" aria-label="예약 내용">
      <h2>{booking.title}</h2>
      <dl>
        {booking.merchantName && <div><dt>예약한 곳</dt><dd>{booking.merchantName}</dd></div>}
        <div><dt>일시</dt><dd>{formatPeriod(booking.startsAt, booking.endsAt)}</dd></div>
        <div><dt>수량</dt><dd>{booking.quantity}개</dd></div>
        <div className="pay-total"><dt>금액</dt><dd>{booking.totalPrice === 0 ? '무료' : `${booking.totalPrice.toLocaleString('ko-KR')}원`}</dd></div>
      </dl>
    </section>
  );
}

function refundGuide(booking: PayBooking) {
  if (booking.refundableUntil && new Date(booking.refundableUntil).getTime() > Date.now()) {
    return `${formatTime(booking.refundableUntil)}까지 취소할 수 있습니다.`;
  }
  return '이 예약은 확정한 뒤에는 취소할 수 없습니다.';
}

interface ContactFormProps {
  token: string;
  booking: PayBooking;
  onNotice: (notice: string) => void;
  onBooking: (booking: PayBooking) => void;
  /** 다른 창에서 결제했거나 기한이 지나 지금 화면이 맞지 않을 때 */
  onStale: () => Promise<void>;
}

function ContactForm({ token, booking, onNotice, onBooking, onStale }: ContactFormProps) {
  const [name, setName] = useState('');
  const [phone, setPhone] = useState('');
  const [errors, setErrors] = useState<Record<string, string>>({});
  const [busy, setBusy] = useState(false);
  const free = booking.totalPrice === 0;

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    if (busy) return;
    setBusy(true);
    setErrors({});
    onNotice('');
    try {
      const saved = await payApi.saveContact(token, name, phone);
      if (saved.payment) {
        await openPaymentWindow(saved.payment, window.location.origin + window.location.pathname, name.trim());
      } else {
        onBooking(saved);
      }
    } catch (error) {
      if (!(error instanceof PayError)) {
        onNotice((error as { code?: string }).code === USER_CANCEL
          ? '결제창을 닫았습니다. 결제된 금액은 없습니다.'
          : '결제창을 열지 못했습니다. 결제된 금액은 없습니다. 잠시 뒤 다시 시도해 주세요.');
      } else if (error.status === 400 && Object.keys(error.fields).length > 0) {
        setErrors(error.fields);
      } else {
        onNotice(error.message);
        if (error.status === 409) await onStale();
      }
    } finally {
      setBusy(false);
    }
  };

  return (
    <form className="pay-form" onSubmit={submit} noValidate>
      <Field id="pay-name" label="이름" value={name} onChange={setName} error={errors.name} autoComplete="name" />
      <Field id="pay-phone" label="연락처" value={phone} onChange={setPhone} error={errors.phone}
        autoComplete="tel" type="tel" placeholder="010-1234-5678" />
      <ul className="pay-terms">
        {booking.expiresAt && <li>{formatClock(booking.expiresAt)}까지 {free ? '확정' : '결제'}하지 않으면 자리가 반환됩니다.</li>}
        <li>{refundGuide(booking)}</li>
        <li>이름과 연락처는 예약 확인과 안내를 위해 예약한 곳에 전달됩니다.</li>
      </ul>
      <button type="submit" className="primary-button" disabled={busy}>
        {busy ? '처리 중' : free ? '예약 확정하기' : `${booking.totalPrice.toLocaleString('ko-KR')}원 결제하기`}
      </button>
    </form>
  );
}

function Field({ id, label, error, onChange, ...input }: {
  id: string; label: string; value: string; error?: string; onChange: (value: string) => void;
  autoComplete: string; type?: string; placeholder?: string;
}) {
  return (
    <div className="pay-field">
      <label htmlFor={id}>{label}</label>
      <input id={id} {...input} onChange={event => onChange(event.target.value)}
        aria-invalid={error ? true : undefined} aria-describedby={error ? `${id}-error` : undefined} />
      {error && <p id={`${id}-error`} role="alert">{error}</p>}
    </div>
  );
}
