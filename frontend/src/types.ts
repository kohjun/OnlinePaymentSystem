export type SaleType = 'FIXED_PRICE' | 'DROP' | 'RAFFLE' | 'AUCTION';
export interface CheckoutStatus {
  status: string;
  phase?: string;
  terminal: boolean;
  retryAfterSeconds?: number;
  workflowId?: string;
  message?: string;
  order?: {
    orderId?: string;
    status?: string;
  };
  payment?: {
    paymentId?: string;
    transactionId?: string;
    amount?: number;
    currency?: string;
    status?: string;
    paymentMethod?: string;
    virtualAccountBank?: string;
    virtualAccountNumber?: string;
    virtualAccountDueDate?: string;
    depositorName?: string;
  };
}
export type EventStatus = 'SCHEDULED' | 'LIVE' | 'ACTIVATION_FAILED' | 'ENDED' | 'CANCELLED';
export type ActivationMode = 'IMMEDIATE' | 'SCHEDULED';
export type ListingStatus = 'DRAFT' | 'PENDING_REVIEW' | 'ACTIVE' | 'REJECTED' | 'PAUSED' | 'ENDED';
export type SellerVerificationStatus = 'UNVERIFIED' | 'PENDING_REVIEW' | 'VERIFIED' | 'REJECTED';
export type FulfillmentStatus = 'NOT_READY' | 'READY_TO_FULFILL' | 'PROCESSING' | 'SHIPPED' | 'DELIVERED' | 'CANCELLED';
export type SellerPayoutStatus = 'HELD' | 'READY_FOR_RELEASE' | 'DISPUTED' | 'RELEASED' | 'CANCELLED' | 'RECOVERY_REQUIRED' | 'RECOVERED';
export type ListingMediaType = 'PRODUCT_IMAGE' | 'AUTHENTICITY_EVIDENCE';

export interface AuthRuntimeConfig {
  mode: 'LOCAL' | 'OIDC';
  authorizationUri?: string;
  tokenUri?: string;
  clientId?: string;
  scopes: string[];
}

export interface ListingMedia {
  mediaId: string;
  listingId: string;
  mediaType: ListingMediaType;
  fileName: string;
  contentType: string;
  sizeBytes: number;
  sortOrder: number;
  url: string;
}

export interface SellerProfile {
  sellerId: string;
  displayName: string;
  status: 'PENDING' | 'ACTIVE' | 'SUSPENDED';
  businessType?: SellerBusinessType;
  legalName?: string;
  businessRegistrationNumber?: string;
  contactEmail?: string;
  contactPhone?: string;
  providerSellerId?: string;
  providerSellerStatus?: ProviderSellerStatus;
  providerSellerSyncedAt?: string;
  verificationStatus: SellerVerificationStatus;
  verificationEvidenceRef?: string;
  verificationNote?: string;
  verificationSubmittedAt?: string;
  verificationReviewedAt?: string;
}

export interface MarketplaceEvent {
  saleEventId: string;
  listingId: string;
  sellerId: string;
  sellerName: string;
  sellerVerificationStatus: string;
  productId: string;
  title: string;
  description: string;
  imageUrl?: string;
  category?: string;
  digitalTicket: boolean;
  saleType: SaleType;
  status: EventStatus;
  activationMode?: ActivationMode;
  activationFailureReason?: string;
  price: number;
  currency: string;
  totalQuantity: number;
  availableQuantity: number;
  maxQuantityPerCustomer?: number;
  minBidIncrement?: number;
  reservePrice?: number;
  startsAt?: string;
  endsAt?: string;
}

export interface Page<T> {
  content: T[];
  totalElements: number;
  totalPages: number;
  number: number;
  size: number;
  first: boolean;
  last: boolean;
}

export interface Identity {
  userId: string;
  customerId: string;
  sellerId?: string;
  roles: string[];
  user?: { displayName?: string; email?: string };
  buyerProfile?: { displayName?: string };
  sellerProfile?: SellerProfile;
  /** 마켓 회원이 아니라 다른 사업자의 예약 담당자일 때만 있다. */
  merchant?: Merchant | null;
}

export interface Merchant {
  tenantId: string;
  name: string;
  status: 'ACTIVE' | 'SUSPENDED';
  createdAt: string;
}

export interface SellerListing {
  listingId: string;
  sellerId: string;
  productId: string;
  name: string;
  description?: string;
  imageUrl?: string;
  category: string;
  itemCondition: string;
  brand?: string;
  tags?: string;
  authenticityNote?: string;
  defectDescription?: string;
  status: ListingStatus;
  price: number;
  totalQuantity: number;
  availableQuantity: number;
  maxQuantityPerCustomer?: number;
  saleEventId?: string;
  saleType?: SaleType;
  saleEventStatus?: EventStatus;
  activationMode?: ActivationMode;
  activationFailureReason?: string;
  startsAt?: string;
  endsAt?: string;
  reviewedBy?: string;
  reviewedAt?: string;
  reviewNote?: string;
}

export interface SellerListingInput {
  name: string;
  description?: string;
  price: number;
  category: string;
  quantity: number;
  imageUrl?: string;
  itemCondition: string;
  brand?: string;
  tags?: string;
  authenticityNote?: string;
  defectDescription?: string;
}

export interface SaleEventInput {
  saleType: SaleType;
  price: number;
  stockQuantity: number;
  maxQuantityPerCustomer: number;
  startsAt?: string;
  endsAt?: string;
  minBidIncrement?: number;
  reservePrice?: number;
  activationMode: ActivationMode;
  publishImmediately: boolean;
}

export interface AuctionBid {
  bidId: string;
  customerId: string;
  bidAmount: number;
  status: string;
  createdAt: string;
}

export interface AuctionStatus {
  saleEventId: string;
  eventStatus: EventStatus;
  highestBid: number;
  highestBidder?: string;
  minNextBid: number;
  closed: boolean;
  reserveMet: boolean;
  closeReason?: 'SOLD' | 'NO_BIDS' | 'RESERVE_NOT_MET' | 'INVENTORY_UNAVAILABLE';
  checkoutAvailable: boolean;
  offerSequence?: number;
  allocationStatus?: string;
  winnerCustomerId?: string;
  currentUserWinning?: boolean;
  secondsRemaining?: number;
  checkoutExpiresAt?: string;
  endsAt?: string;
  history: AuctionBid[];
}

export interface RaffleStatus {
  saleEventId: string;
  eventStatus: EventStatus;
  entryCount: number;
  winnerCount: number;
  completedCheckoutCount: number;
  entered?: boolean;
  winner?: boolean;
  drawn: boolean;
  entryStatus?: string;
  checkoutStatus?: string;
  offerSequence?: number;
  allocationStatus?: string;
  winnerAliases: string[];
  drawSeedCommitment?: string;
  entrySnapshotHash?: string;
  endsAt?: string;
  checkoutExpiresAt?: string;
}

export type PaymentMethodChoice = 'CREDIT_CARD' | 'BANK_TRANSFER' | 'VIRTUAL_ACCOUNT' | 'TOSS_PAY';
export type SellerBusinessType = 'INDIVIDUAL' | 'INDIVIDUAL_BUSINESS' | 'CORPORATE';
export type ProviderSellerStatus =
  | 'UNREGISTERED'
  | 'APPROVAL_REQUIRED'
  | 'PARTIALLY_APPROVED'
  | 'KYC_REQUIRED'
  | 'APPROVED'
  | 'REJECTED';

export interface SettlementStatement {
  statementId: string;
  sellerId: string;
  periodStart: string;
  periodEnd: string;
  payoutCount: number;
  grossAmount: number;
  pgFeeAmount: number;
  platformFeeAmount: number;
  feeVatAmount: number;
  netAmount: number;
  currency: string;
  status: string;
  createdAt: string;
  updatedAt?: string;
}

export interface SandboxStatus {
  enabled: boolean;
  provider?: string;
  jweMode?: string;
}

/** 가상계좌 결제를 취소할 때 돈을 돌려받을 구매자 계좌 */
export interface RefundAccount {
  bankCode: string;
  accountNumber: string;
  holderName: string;
}

export interface PaymentConfig {
  virtualAccountEnabled?: boolean;
}

export interface TossIntent {
  intentId: string;
  orderId: string;
  orderName: string;
  amount: number;
  currency: string;
  customerKey: string;
  clientKey: string;
  successUrl: string;
  failUrl: string;
  status?: string;
  paymentMethod?: string;
  virtualAccountBank?: string;
  virtualAccountNumber?: string;
  virtualAccountDueDate?: string;
  depositorName?: string;
  /** 결제창에 넘길 입금 기한. 서버가 받아 주는 기한과 같아야 한다. */
  virtualAccountValidHours?: number;
  expiresAt?: string;
}

export interface MarketplaceOrder {
  marketplaceOrderId: string;
  /** 결제에 쓴 주문 번호 */
  orderId?: string;
  /** 환불 계좌가 없거나 거절돼 환불이 멈췄다. */
  refundAccountRequired?: boolean;
  /** 가상계좌 입금이 취소돼 다시 입금되기를 기다린다. */
  depositReversed?: boolean;
  sellerId: string;
  customerId?: string;
  saleEventId?: string;
  listingId?: string;
  productId?: string;
  quantity?: number;
  title?: string;
  amount: number;
  currency: string;
  status: string;
  fulfillmentStatus: string;
  cancellationStatus?: string;
  paymentMethod?: string;
  seatId?: string;
  trackingCarrier?: string;
  trackingNumber?: string;
  buyerConfirmedAt?: string;
  autoConfirmAt?: string;
  disputedAt?: string;
  disputeReason?: string;
  disputeResolution?: string;
  shippingRecipientName?: string;
  shippingContactPhone?: string;
  shippingPostalCode?: string;
  shippingAddress?: string;
  shippingMemo?: string;
  shippedAt?: string;
  fulfilledAt?: string;
  createdAt: string;
}

export interface MarketplaceNotification {
  notificationId: string;
  notificationType: string;
  title: string;
  message: string;
  actionPath?: string;
  aggregateType?: string;
  aggregateId?: string;
  read: boolean;
  readAt?: string;
  createdAt: string;
}

export interface NotificationInbox {
  notifications: MarketplaceNotification[];
  unreadCount: number;
}

export interface SellerPayout {
  payoutId: string;
  sellerId: string;
  sourceType: string;
  sourceId: string;
  paymentMethod?: string;
  grossAmount: number;
  pgFee?: number;
  pgFeeRate?: number;
  platformFee: number;
  platformFeeRate?: number;
  feeVat?: number;
  netAmount: number;
  feePolicyVersion?: string;
  scheduleType?: 'SCHEDULED' | 'EXPRESS';
  scheduledPayoutDate?: string;
  statementId?: string;
  status: SellerPayoutStatus;
  transferStatus?: 'CREATED' | 'PROCESSING' | 'SUCCEEDED' | 'FAILED' | 'UNKNOWN';
  providerTransferId?: string;
  providerStatus?: string;
  transferFailureReason?: string;
  transferCompletedAt?: string;
  createdAt: string;
  releasedAt?: string;
}

export interface SellerPayoutAccount {
  payoutAccountId: string;
  sellerId: string;
  accountRef: string;
  bankCode: string;
  bankName: string;
  accountHolderName: string;
  accountLast4: string;
  businessType?: SellerBusinessType;
  legalName?: string;
  businessRegistrationNumber?: string;
  contactEmail?: string;
  contactPhone?: string;
  providerSellerId?: string;
  providerSellerStatus?: ProviderSellerStatus;
  status: 'PENDING_REVIEW' | 'VERIFIED' | 'REJECTED';
  reviewNote?: string;
  submittedAt?: string;
  reviewedAt?: string;
}

export interface SellerPayoutAccountInput {
  accountRef?: string;
  accountNumber?: string;
  bankCode: string;
  bankName: string;
  accountHolderName: string;
  accountLast4?: string;
  businessType?: SellerBusinessType;
  legalName?: string;
  businessRegistrationNumber?: string;
  contactEmail?: string;
  contactPhone?: string;
  note?: string;
}

export interface AdminQueueAction {
  action: string;
  label: string;
  tone: 'success' | 'danger' | 'neutral';
  noteRequired: boolean;
}

export interface AdminQueueItem {
  id: string;
  type: string;
  status: string;
  title: string;
  ownerId?: string;
  amount?: number;
  createdAt?: string;
  metadata: Record<string, unknown>;
  actions: AdminQueueAction[];
}

export interface AdminQueueSummary {
  queue: string;
  label: string;
  count: number;
  items: AdminQueueItem[];
}

export interface AdminOperationsQueues {
  generatedAt: string;
  totalOpen: number;
  queues: AdminQueueSummary[];
}

export interface AdminAuditEvent {
  eventId: string;
  actorId: string;
  actorRoles?: string;
  action: string;
  queue: string;
  resourceId: string;
  outcome: string;
  reason?: string;
  ipAddress?: string;
  createdAt: string;
}

export interface AdminOperationsAudit {
  generatedAt: string;
  events: AdminAuditEvent[];
}

export type BookingCancellationStatus = 'AWAITING_APPROVAL' | 'PROCESSING' | 'COMPLETED' | 'REJECTED' | 'FAILED';

export type BookingStatus = 'HELD' | 'AWAITING_PAYMENT' | 'PAYMENT_PROCESSING' | 'CONFIRMED' | 'PAYMENT_FAILED'
  | 'EXPIRED' | 'RELEASED' | 'CANCELLED';

/** 시각은 모두 예약한 곳의 시간대로 적혀 있다. */
export interface AdminBooking {
  bookingId: string;
  status: BookingStatus;
  slot: { slotId: string; title: string; startsAt: string; endsAt: string };
  quantity: number;
  totalPrice: { amount: number };
  /** 이름과 연락처는 고객이 결제 페이지에 입력한 뒤에 있다. */
  customer: { reference: string; name?: string; phone?: string };
  /** 아직 결제하지 않은 예약에만 있다. */
  expiresAt?: string;
  createdAt: string;
  /** 취소를 요청한 적이 있으면 있다. */
  cancellation?: {
    status: BookingCancellationStatus;
    refund: { amount: number };
    reason?: string;
    rejectionReason?: string;
    requestedAt: string;
  };
}

/** 취소를 요청한 적이 있는 예약 */
export type CancelledBooking = AdminBooking & { cancellation: NonNullable<AdminBooking['cancellation']> };

/** 전체 개수 없이 다음 쪽만 이어 읽는 목록. */
export interface CursorPage<T> {
  items: T[];
  nextCursor?: string;
}

export interface AdminBookingQuery {
  status?: BookingStatus;
  slotId?: string;
  cursor?: string;
}

export interface OfferingInput {
  title: string;
  description?: string;
}

/** 예약 API로 파는 상품. 마켓플레이스의 상품과는 다르다. */
export interface AdminOffering extends OfferingInput {
  offeringId: string;
  updatedAt: string;
}

export interface SlotInput {
  offeringId: string;
  startsAt: string;
  endsAt: string;
  timeZone: string;
  status: 'OPEN' | 'CLOSED';
  unitPrice: { amount: number; currency: 'KRW' };
  capacity: number;
  maxQuantityPerBooking: number;
  /** 보낼 때 생략하면 시작 시각이다. */
  salesEndAt?: string;
  /** 없으면 고객이 취소를 요청할 수 없다. */
  refundableUntil?: string;
}

/** 시각은 모두 {@code timeZone}의 시각으로 적혀 있다. */
export interface AdminSlot extends SlotInput {
  slotId: string;
  title: string;
  availableQuantity: number;
  salesEndAt: string;
  updatedAt: string;
}

export type ApiKeyKind = 'SERVER' | 'AGENT';

export interface ApiKey {
  apiKeyId: string;
  name: string;
  kind: ApiKeyKind;
  scopes: string[];
  hint: string;
  createdAt: string;
  expiresAt?: string;
  revokedAt?: string;
}

export interface ApiKeyInput {
  name: string;
  kind: ApiKeyKind;
  scopes: string[];
  expiresAt?: string;
}

export interface SystemHealth {
  status: string;
  components?: Record<string, { status?: string; connected?: boolean }>;
  timestamp: number;
  error?: string;
}

export interface ReadinessCheck {
  id: string;
  name: string;
  status: 'PASS' | 'WARN' | 'FAIL';
  blocking: boolean;
  message: string;
}

export interface DistributionReadiness {
  status: string;
  releasable: boolean;
  mode: string;
  brandName: string;
  releaseChannel: string;
  checks: ReadinessCheck[];
  blockingIssues: string[];
  warnings: string[];
  timestamp: number;
}

export interface InventoryMismatch {
  productId: string;
  postgresAvailable?: number;
  redisAvailable?: number;
  postgresReserved?: number;
  redisReserved?: number;
  reason: string;
}

export interface InventoryInspection {
  status: 'CONSISTENT' | 'MISMATCH_DETECTED' | 'UNAVAILABLE';
  mismatchCount: number;
  mismatches: InventoryMismatch[];
  message: string;
}

export interface QueueStatus {
  status: 'ACTIVE' | 'WAITING' | 'NONE';
  rank: number;
  waitingTime: number;
  queueEnabled: boolean;
  message: string;
}

export interface TicketSeat {
  seatId: string;
  section: string;
  rowLabel: string;
  seatNumber: number;
  label: string;
  status: 'AVAILABLE' | 'HELD' | 'SOLD';
  ownedByCurrentUser: boolean;
  holdExpiresAt?: string;
}

export interface TicketSeatMap {
  saleEventId: string;
  eventStatus: EventStatus;
  totalCount: number;
  availableCount: number;
  heldCount: number;
  soldCount: number;
  holdSeconds: number;
  seats: TicketSeat[];
}

export interface TicketSeatHold {
  saleEventId: string;
  seatId: string;
  status: 'HELD';
  expiresAt: string;
}

export interface ShippingAddress {
  addressId: string;
  label?: string;
  recipientName: string;
  contactPhone: string;
  postalCode?: string;
  addressLine1: string;
  addressLine2?: string;
  deliveryMemo?: string;
  defaultAddress: boolean;
}

export interface SellerReview {
  reviewId: string;
  marketplaceOrderId: string;
  reviewerCustomerId: string;
  targetSellerId: string;
  rating: number;
  comment?: string;
  createdAt?: string;
}

export interface WishlistItem {
  wishlistItemId: string;
  saleEventId: string;
  createdAt?: string;
  /** 판매가 끝났거나 비공개로 바뀐 이벤트는 비어 있을 수 있다. */
  event?: MarketplaceEvent;
}

export interface AuthToken {
  accessToken: string;
  tokenType: string;
  expiresIn: number;
  userId: string;
  customerId: string;
  email: string;
  displayName: string;
  roles: string[];
}
