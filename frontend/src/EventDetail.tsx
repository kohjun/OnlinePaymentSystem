import { useEffect, useMemo, useState } from 'react';
import { ArrowLeft, CheckCircle2, ChevronLeft, ChevronRight, Flag, Gavel, Loader2, LockKeyhole, LogIn, Radio, ShieldCheck, Star, Ticket, Users } from 'lucide-react';
import { ApiError, api, openTossPayment } from './api';
import { formatMoney } from './EventCard';
import { EMPTY_REFUND_ACCOUNT, RefundAccountFields, refundAccountError } from './RefundAccount';
import { TicketPanel } from './TicketPanel';
import type { AuctionStatus, Identity, ListingMedia, MarketplaceEvent, PaymentMethodChoice, RaffleStatus, RefundAccount, SellerReview } from './types';

const PAYMENT_METHOD_OPTIONS: { value: PaymentMethodChoice; label: string; feeHint: string }[] = [
  { value: 'CREDIT_CARD', label: '신용·체크카드', feeHint: 'PG 3.2%' },
  { value: 'BANK_TRANSFER', label: '실시간 계좌이체', feeHint: 'PG 1.8%' },
  { value: 'VIRTUAL_ACCOUNT', label: '가상계좌 (무통장)', feeHint: '400원' },
  { value: 'TOSS_PAY', label: '토스페이', feeHint: 'PG 3.0%' },
];

/** 결제수단과, 가상계좌일 때만 필요한 환불 계좌. 세 가지 판매 방식의 화면이 함께 쓴다. */
interface PaymentChoice {
  paymentMethod: PaymentMethodChoice;
  setPaymentMethod: (next: PaymentMethodChoice) => void;
  refundAccount: RefundAccount;
  setRefundAccount: (next: RefundAccount) => void;
  virtualAccountEnabled: boolean;
}

function PaymentMethodSelector({ paymentMethod: value, setPaymentMethod: onChange, refundAccount, setRefundAccount,
  virtualAccountEnabled, disabled }: PaymentChoice & { disabled?: boolean }) {
  return (<>
    <div className="payment-method-picker" role="group" aria-label="결제 수단 선택">
      {PAYMENT_METHOD_OPTIONS.filter(option => virtualAccountEnabled || option.value !== 'VIRTUAL_ACCOUNT').map(option => (
        <button
          key={option.value}
          type="button"
          className={`chip-button${value === option.value ? ' is-selected' : ''}`}
          aria-pressed={value === option.value}
          onClick={() => onChange(option.value)}
          disabled={disabled}
        >
          <span>{option.label}</span>
          <small>{option.feeHint}</small>
        </button>
      ))}
    </div>
    {value === 'VIRTUAL_ACCOUNT' && <RefundAccountFields value={refundAccount} onChange={setRefundAccount} disabled={disabled} />}
  </>);
}

interface Props {
  event: MarketplaceEvent;
  identity?: Identity;
  onClose: () => void;
  onRequireAuthentication: () => void;
  notify: (message: string, tone?: 'success' | 'error' | 'info') => void;
}

export function EventDetail({ event, identity, onClose, onRequireAuthentication, notify }: Props) {
  const [auction, setAuction] = useState<AuctionStatus>();
  const [raffle, setRaffle] = useState<RaffleStatus>();
  const [bidAmount, setBidAmount] = useState('');
  const [busy, setBusy] = useState(false);
  const [streamState, setStreamState] = useState<'connecting' | 'live' | 'retrying'>('connecting');
  const [tick, setTick] = useState(0);
  const [reportOpen, setReportOpen] = useState(false);
  const [reportReason, setReportReason] = useState('MISLEADING');
  const [reportDetails, setReportDetails] = useState('');
  const [reviews, setReviews] = useState<SellerReview[]>();
  const [productImages, setProductImages] = useState<ListingMedia[]>([]);
  const [imageIndex, setImageIndex] = useState(0);
  const [selectedMethod, setPaymentMethod] = useState<PaymentMethodChoice>('CREDIT_CARD');
  const [virtualAccountEnabled, setVirtualAccountEnabled] = useState(false);
  const [refundAccount, setRefundAccount] = useState<RefundAccount>(EMPTY_REFUND_ACCOUNT);
  // 선택지에서 사라진 가상계좌가 선택된 채로 결제되지 않게 한다.
  const paymentMethod = !virtualAccountEnabled && selectedMethod === 'VIRTUAL_ACCOUNT' ? 'CREDIT_CARD' : selectedMethod;
  const paymentChoice: PaymentChoice = { paymentMethod, setPaymentMethod, refundAccount, setRefundAccount, virtualAccountEnabled };

  useEffect(() => {
    let cancelled = false;
    // 판매자 평판은 구매 판단의 근거이므로 실패해도 상세 화면 전체를
    // 막지 않는다. 조회에 실패하면 빈 목록으로 두고 안내만 바꾼다.
    api.listSellerReviews(event.sellerId)
      .then(loaded => { if (!cancelled) setReviews(loaded); })
      .catch(() => { if (!cancelled) setReviews([]); });
    return () => { cancelled = true; };
  }, [event.sellerId]);

  useEffect(() => {
    let cancelled = false;
    setImageIndex(0);
    api.publicListingImages(event.listingId)
      .then(images => { if (!cancelled) setProductImages(images); })
      .catch(() => { if (!cancelled) setProductImages([]); });
    return () => { cancelled = true; };
  }, [event.listingId]);

  useEffect(() => {
    let cancelled = false;
    // 서버가 가상계좌를 켰다고 답했을 때만 보여준다. 조회에 실패하면 숨긴다.
    api.paymentConfig()
      .then(config => { if (!cancelled) setVirtualAccountEnabled(config.virtualAccountEnabled === true); })
      .catch(() => { if (!cancelled) setVirtualAccountEnabled(false); });
    return () => { cancelled = true; };
  }, [event.saleEventId]);

  useEffect(() => {
    const timer = window.setInterval(() => setTick(value => value + 1), 1000);
    return () => window.clearInterval(timer);
  }, []);

  useEffect(() => {
    if (event.saleType === 'AUCTION') {
      const statusRequest = identity
        ? Promise.all([api.auctionStatus(event.saleEventId), api.auctionMe(event.saleEventId)])
            .then(([publicStatus, mine]) => ({ ...publicStatus, currentUserWinning: mine.currentUserWinning }))
        : api.auctionStatus(event.saleEventId);
      void statusRequest
        .then(publicStatus => {
          setAuction(publicStatus);
          setBidAmount(String(publicStatus.minNextBid));
        })
        .catch(error => notify(messageOf(error), 'error'));
      return connectStream(
        `/api/marketplace/events/${encodeURIComponent(event.saleEventId)}/auction/stream`,
        ['auction-status', 'bid-placed', 'auction-closed', 'winner-offered', 'winner-offer-expired', 'sale-started', 'sale-activation-failed'],
        () => void api.auctionStatus(event.saleEventId).then(publicStatus =>
          setAuction(previous => ({ ...publicStatus, currentUserWinning: previous?.currentUserWinning }))),
        setStreamState
      );
    }
    if (event.saleType === 'RAFFLE') {
      void api.raffleStatus(event.saleEventId, identity?.customerId)
        .then(setRaffle)
        .catch(error => notify(messageOf(error), 'error'));
      return connectStream(
        `/api/marketplace/events/${encodeURIComponent(event.saleEventId)}/raffle/stream`,
        ['raffle-status', 'entry-count-changed', 'raffle-drawn', 'winner-checkout-updated', 'winner-offered', 'winner-offer-expired', 'sale-started', 'sale-activation-failed'],
        () => void api.raffleStatus(event.saleEventId, identity?.customerId).then(setRaffle),
        setStreamState
      );
    }
  }, [event.saleEventId, event.saleType, identity?.customerId, notify]);

  const secondsRemaining = useMemo(() => {
    void tick;
    if (!event.endsAt) return undefined;
    return Math.max(0, Math.floor((new Date(event.endsAt).getTime() - Date.now()) / 1000));
  }, [event.endsAt, tick]);
  const isTicketEvent = event.digitalTicket
    && (event.saleType === 'FIXED_PRICE' || event.saleType === 'DROP');
  const imageUrls = productImages.length
    ? productImages.map(image => image.url)
    : event.imageUrl ? [event.imageUrl] : [];
  const activeImage = imageUrls[Math.min(imageIndex, Math.max(0, imageUrls.length - 1))];

  async function perform(action: () => Promise<void>) {
    setBusy(true);
    try {
      await action();
    } catch (error) {
      const apiError = error as ApiError;
      notify(`${messageOf(error)}${apiError.correlationId ? ` · 문의 코드 ${apiError.correlationId}` : ''}`, 'error');
    } finally {
      setBusy(false);
    }
  }

  function performAuthenticated(action: (actor: Identity) => Promise<void>) {
    if (!identity) {
      notify('거래를 계속하려면 로그인해 주세요.', 'info');
      onRequireAuthentication();
      return Promise.resolve();
    }
    return perform(() => action(identity));
  }

  const checkout = (
    type: 'DIRECT' | 'RAFFLE_WINNER' | 'AUCTION_WINNER',
    amount: number,
    options?: { seatId?: string; digitalDelivery?: boolean; paymentMethod?: PaymentMethodChoice }
  ) => performAuthenticated(async actor => {
    const chosenMethod = options?.paymentMethod ?? paymentMethod;
    const refundAccountProblem = chosenMethod === 'VIRTUAL_ACCOUNT' ? refundAccountError(refundAccount) : undefined;
    if (refundAccountProblem) throw new ApiError(refundAccountProblem, 422, 'REFUND_ACCOUNT_REQUIRED');
    let shippingAddressId: string | undefined;
    if (!options?.digitalDelivery) {
      const addresses = await api.addresses();
      shippingAddressId = addresses.find(address => address.defaultAddress)?.addressId;
      if (!shippingAddressId) {
        throw new ApiError('결제 전에 기본 배송지를 등록해 주세요.', 409, 'DEFAULT_SHIPPING_ADDRESS_REQUIRED');
      }
    }
    const intent = await api.createIntent(event.saleEventId, type, amount, {
      seatId: options?.seatId,
      shippingAddressId,
      paymentMethod: chosenMethod,
      refundAccount: chosenMethod === 'VIRTUAL_ACCOUNT' ? refundAccount : undefined
    });
    await openTossPayment(
      intent,
      actor.buyerProfile?.displayName ?? actor.user?.displayName ?? '에브리세일 고객',
      chosenMethod
    );
  });

  const enterRaffle = () => performAuthenticated(async actor => {
    await api.enterRaffle(event.saleEventId);
    setRaffle(await api.raffleStatus(event.saleEventId, actor.customerId));
    notify('래플 응모가 완료되었습니다.', 'success');
  });

  const placeBid = () => performAuthenticated(async () => {
    const amount = Number(bidAmount);
    if (!Number.isFinite(amount) || amount < (auction?.minNextBid ?? 0)) {
      throw new ApiError(`최소 입찰가는 ${formatMoney(auction?.minNextBid ?? 0)}입니다.`, 422, 'BID_TOO_LOW');
    }
    await api.bid(event.saleEventId, amount);
    const [publicStatus, mine] = await Promise.all([api.auctionStatus(event.saleEventId), api.auctionMe(event.saleEventId)]);
    setAuction({ ...publicStatus, currentUserWinning: mine.currentUserWinning });
    setBidAmount(String(publicStatus.minNextBid));
    notify('입찰이 정상적으로 반영되었습니다.', 'success');
  });

  const submitReport = () => performAuthenticated(async () => {
    await api.reportListing(event.listingId, reportReason, reportDetails);
    setReportOpen(false);
    setReportDetails('');
    notify('신고가 접수되었습니다. 운영팀이 검토합니다.', 'success');
  });

  return (
    <section className="detail-view" aria-labelledby="event-detail-title">
      <header className="detail-view__header">
        <button className="icon-button" type="button" onClick={onClose} title="목록으로"><ArrowLeft /></button>
        <div><span>{event.sellerName}{event.sellerVerificationStatus === 'VERIFIED' ? ' · 본인 확인 판매자' : ' · 확인 진행 중'}</span><h1 id="event-detail-title">{event.title}</h1></div>
        {(event.saleType === 'AUCTION' || event.saleType === 'RAFFLE') && (
          <span className={`stream-state stream-state--${streamState}`}><Radio size={14} />{streamLabel(streamState)}</span>
        )}
      </header>

      <div className="detail-layout">
        <div className="detail-media">
          <div className="detail-media__stage">
            {activeImage ? <img src={activeImage} alt={`${event.title} 상품 이미지 ${imageIndex + 1}`} /> : <div className="detail-media__fallback">EVERYSALE</div>}
            {imageUrls.length > 1 && <>
              <button className="detail-media__nav detail-media__nav--previous" type="button" title="이전 이미지" onClick={() => setImageIndex(index => (index - 1 + imageUrls.length) % imageUrls.length)}><ChevronLeft /></button>
              <button className="detail-media__nav detail-media__nav--next" type="button" title="다음 이미지" onClick={() => setImageIndex(index => (index + 1) % imageUrls.length)}><ChevronRight /></button>
              <span className="detail-media__count">{imageIndex + 1} / {imageUrls.length}</span>
            </>}
          </div>
          {imageUrls.length > 1 && <div className="detail-media__thumbs" aria-label="상품 이미지 선택">
            {imageUrls.map((url, index) => <button key={url} className={index === imageIndex ? 'active' : ''} type="button" onClick={() => setImageIndex(index)} aria-label={`상품 이미지 ${index + 1}`} aria-current={index === imageIndex ? 'true' : undefined}><img src={url} alt="" /></button>)}
          </div>}
        </div>
        <div className="detail-commerce">
          <div className="detail-price"><span>판매 기준가</span><strong>{formatMoney(event.price)}</strong></div>
          <p className="detail-description">{event.description || '판매자가 등록한 상세 설명을 준비 중입니다.'}</p>
          <button className="text-button" type="button" onClick={() => identity ? setReportOpen(true) : void performAuthenticated(async () => undefined)}><Flag />상품 신고</button>

          <div className="trust-row">
            <span><ShieldCheck />안전 결제</span><span><LockKeyhole />거래 기록 보호</span>
            <span><CheckCircle2 />{event.sellerVerificationStatus === 'VERIFIED' ? '본인 확인 완료' : '판매자 확인 중'}</span>
          </div>

          <SellerReviewPanel sellerName={event.sellerName} reviews={reviews} />

          {(event.saleType === 'FIXED_PRICE' || event.saleType === 'DROP') && !isTicketEvent && (
            <div className="action-panel">
              <div className="stock-line"><span>구매 가능 수량</span><strong>{event.availableQuantity.toLocaleString('ko-KR')}개</strong></div>
              <PaymentMethodSelector {...paymentChoice} disabled={busy} />
              <button className="primary-button" disabled={busy || event.status !== 'LIVE' || event.availableQuantity < 1}
                      onClick={() => void checkout('DIRECT', event.price)}>
                {busy ? <Loader2 className="spin" /> : identity ? <LockKeyhole /> : <LogIn />} {identity ? 'Toss로 안전하게 결제' : '로그인 후 구매'}
              </button>
            </div>
          )}

          {isTicketEvent && <TicketPanel event={event} checkoutBusy={busy} notify={notify} virtualAccountEnabled={virtualAccountEnabled}
            refundAccount={refundAccount} setRefundAccount={setRefundAccount}
            checkout={(seatId, seatPaymentMethod) => checkout('DIRECT', event.price, { seatId, digitalDelivery: true, paymentMethod: seatPaymentMethod })} />}

          {event.saleType === 'AUCTION' && <AuctionPanel status={auction} bidAmount={bidAmount} setBidAmount={setBidAmount}
            busy={busy} authenticated={Boolean(identity)} secondsRemaining={secondsRemaining} placeBid={placeBid}
            payment={paymentChoice}
            checkout={() => void checkout('AUCTION_WINNER', auction?.highestBid ?? event.price)} />}

          {event.saleType === 'RAFFLE' && <RafflePanel status={raffle} busy={busy} authenticated={Boolean(identity)} enter={enterRaffle}
            payment={paymentChoice}
            checkout={() => void checkout('RAFFLE_WINNER', event.price)} />}
        </div>
      </div>
      {reportOpen && <div className="modal-backdrop" role="presentation" onMouseDown={event => { if (event.target === event.currentTarget) setReportOpen(false); }}>
        <section className="modal" role="dialog" aria-modal="true" aria-labelledby="report-title">
          <header><h2 id="report-title">상품 신고</h2><button className="icon-button" onClick={() => setReportOpen(false)} title="닫기"><ArrowLeft /></button></header>
          <label>신고 사유<select value={reportReason} onChange={event => setReportReason(event.target.value)}>
            <option value="COUNTERFEIT">위조품 의심</option><option value="PROHIBITED_ITEM">판매 금지 상품</option>
            <option value="FRAUD">사기 의심</option><option value="MISLEADING">설명과 다른 정보</option><option value="OTHER">기타</option>
          </select></label>
          <label>상세 내용<textarea maxLength={2000} value={reportDetails} onChange={event => setReportDetails(event.target.value)} /></label>
          <button className="primary-button" disabled={busy} onClick={() => void submitReport()}><Flag />신고 접수</button>
        </section>
      </div>}
    </section>
  );
}

function AuctionPanel({ status, bidAmount, setBidAmount, busy, authenticated, secondsRemaining, placeBid, payment, checkout }: {
  status?: AuctionStatus; bidAmount: string; setBidAmount: (value: string) => void; busy: boolean;
  authenticated: boolean; secondsRemaining?: number; placeBid: () => void;
  payment: PaymentChoice; checkout: () => void;
}) {
  if (!status) return <div className="action-panel loading-line"><Loader2 className="spin" />경매 상태 확인 중</div>;
  return <div className="action-panel">
    <div className="live-metrics">
      <div><span>현재 최고가</span><strong>{formatMoney(status.highestBid)}</strong><small>{status.highestBidder ?? '첫 입찰 대기'}</small></div>
      <div><span>남은 시간</span><strong>{formatDuration(secondsRemaining ?? status.secondsRemaining)}</strong><small>마감 직전 입찰 시 자동 연장</small></div>
    </div>
    {!status.closed && <form onSubmit={event => { event.preventDefault(); placeBid(); }} className="bid-form">
      <label htmlFor="bidAmount">입찰 금액</label>
      <div><input id="bidAmount" type="number" min={status.minNextBid} step="1000" value={bidAmount}
                  onChange={event => setBidAmount(event.target.value)} /><button className="primary-button" disabled={busy}><Gavel />{authenticated ? '입찰' : '로그인 후 입찰'}</button></div>
      <small>최소 다음 입찰가 {formatMoney(status.minNextBid)}</small>
    </form>}
    {status.closed && status.currentUserWinning && status.checkoutAvailable && (
      <>
        <PaymentMethodSelector {...payment} disabled={busy} />
        <button className="primary-button" disabled={busy} onClick={checkout}><LockKeyhole />낙찰 상품 결제</button>
      </>
    )}
    {status.currentUserWinning && status.offerSequence && <div className="result-notice result-notice--success">결제 제안 {status.offerSequence}순위가 배정되었습니다.</div>}
    {status.closed && status.allocationStatus === 'EXPIRED' && <div className="result-notice">결제 기한이 만료되어 차순위 입찰자에게 기회가 이전되었습니다.</div>}
    {status.closed && status.closeReason === 'RESERVE_NOT_MET' && <div className="result-notice">낙찰 하한가에 도달하지 않아 유찰되었습니다.</div>}
    {status.closed && status.closeReason === 'NO_BIDS' && <div className="result-notice">입찰 없이 경매가 종료되었습니다.</div>}
    {status.closed && status.closeReason === 'INVENTORY_UNAVAILABLE' && <div className="result-notice">재고 확인 문제로 낙찰이 보류되었습니다.</div>}
    {status.closed && !status.currentUserWinning && !status.closeReason && <div className="result-notice">경매가 종료되었습니다.</div>}
    <div className="bid-history"><h3>최근 입찰</h3>{status.history?.slice(0, 6).map(bid => <div key={bid.bidId}><span>{bid.customerId}</span><strong>{formatMoney(bid.bidAmount)}</strong></div>)}</div>
  </div>;
}

function RafflePanel({ status, busy, authenticated, enter, payment, checkout }: {
  status?: RaffleStatus; busy: boolean; authenticated: boolean; enter: () => void;
  payment: PaymentChoice; checkout: () => void;
}) {
  if (!status) return <div className="action-panel loading-line"><Loader2 className="spin" />래플 상태 확인 중</div>;
  return <div className="action-panel">
    <div className="live-metrics">
      <div><span>총 응모</span><strong>{status.entryCount.toLocaleString('ko-KR')}명</strong><small><Users size={13} /> 중복 응모 방지</small></div>
      <div><span>추첨 상태</span><strong>{status.drawn ? '추첨 완료' : '응모 중'}</strong><small><Ticket size={13} /> 서버 검증 추첨</small></div>
    </div>
    {!status.drawn && !status.entered && <button className="primary-button" disabled={busy} onClick={enter}><Ticket />{authenticated ? '래플 응모' : '로그인 후 응모'}</button>}
    {!status.drawn && status.entered && <div className="result-notice result-notice--success"><CheckCircle2 />응모가 완료되었습니다.</div>}
    {status.drawn && status.winner && status.checkoutStatus === 'PENDING' && (
      <>
        <PaymentMethodSelector {...payment} disabled={busy} />
        <button className="primary-button" disabled={busy} onClick={checkout}><LockKeyhole />당첨 상품 결제</button>
      </>
    )}
    {status.drawn && status.winner && status.offerSequence && <div className="result-notice result-notice--success">당첨 결제 제안 {status.offerSequence}순위가 배정되었습니다.</div>}
    {status.drawn && status.winner && status.checkoutStatus === 'COMPLETED' && <div className="result-notice result-notice--success"><CheckCircle2 />당첨 결제가 완료되었습니다.</div>}
    {status.drawn && status.checkoutStatus === 'EXPIRED' && <div className="result-notice">결제 기한이 만료되어 다음 순위 참여자에게 기회가 이전되었습니다.</div>}
    {status.drawn && !status.winner && status.checkoutStatus !== 'EXPIRED' && <div className="result-notice">이번 추첨에는 선정되지 않았습니다.</div>}
    {status.drawSeedCommitment && <details className="audit-detail"><summary>추첨 검증 정보</summary><code>{status.drawSeedCommitment}</code><code>{status.entrySnapshotHash}</code></details>}
  </div>;
}

/**
 * 판매자 평판 표시.
 *
 * 구매자는 주문 후 판매자를 평가할 수 있었지만 그 평가를 읽을 화면이
 * 없었다. C2C에서 평판은 구매 판단의 근거이므로 상세 화면에서 바로
 * 보이게 한다. 검수를 통과한 리뷰만 서버가 내려준다.
 */
function SellerReviewPanel({ sellerName, reviews }: { sellerName: string; reviews?: SellerReview[] }) {
  if (!reviews) {
    return <div className="seller-reviews loading-line"><Loader2 className="spin" />판매자 평가 확인 중</div>;
  }

  if (reviews.length === 0) {
    return (
      <section className="seller-reviews" aria-labelledby="seller-reviews-title">
        <h2 id="seller-reviews-title">판매자 평가</h2>
        <p className="seller-reviews__empty">아직 등록된 구매자 평가가 없습니다.</p>
      </section>
    );
  }

  const average = reviews.reduce((sum, review) => sum + review.rating, 0) / reviews.length;

  return (
    <section className="seller-reviews" aria-labelledby="seller-reviews-title">
      <h2 id="seller-reviews-title">판매자 평가</h2>
      <p className="seller-reviews__summary">
        <Star size={14} aria-hidden="true" />
        <strong>{average.toFixed(1)}</strong>
        <span>{sellerName} · 구매자 평가 {reviews.length.toLocaleString('ko-KR')}건</span>
      </p>
      <ul className="seller-reviews__list">
        {reviews.slice(0, 5).map(review => (
          <li key={review.reviewId}>
            <span className="seller-reviews__rating" aria-label={`별점 ${review.rating}점`}>
              {'★'.repeat(review.rating)}{'☆'.repeat(Math.max(0, 5 - review.rating))}
            </span>
            {review.comment && <p>{review.comment}</p>}
          </li>
        ))}
      </ul>
    </section>
  );
}

function connectStream(url: string, names: string[], receive: (payload: any) => void,
                       setState: (state: 'connecting' | 'live' | 'retrying') => void) {
  const source = new EventSource(url);
  source.onopen = () => setState('live');
  source.onerror = () => setState('retrying');
  names.forEach(name => source.addEventListener(name, event => {
    setState('live');
    try { receive(JSON.parse((event as MessageEvent).data)); } catch { /* next status event repairs the view */ }
  }));
  return () => source.close();
}

function messageOf(error: unknown) { return error instanceof Error ? error.message : '요청 처리 중 오류가 발생했습니다.'; }
function streamLabel(state: string) { return state === 'live' ? '실시간 연결' : state === 'retrying' ? '재연결 중' : '연결 중'; }
function formatDuration(seconds?: number) {
  if (seconds == null) return '--:--:--';
  const h = Math.floor(seconds / 3600).toString().padStart(2, '0');
  const m = Math.floor((seconds % 3600) / 60).toString().padStart(2, '0');
  const s = Math.floor(seconds % 60).toString().padStart(2, '0');
  return `${h}:${m}:${s}`;
}
