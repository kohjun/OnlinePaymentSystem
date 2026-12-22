package com.example.payment.application.service;

import com.example.payment.domain.entity.TossPaymentIntent;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.model.marketplace.AuctionSettlement;
import com.example.payment.domain.model.marketplace.AuctionSettlementStatus;
import com.example.payment.domain.model.marketplace.ListingStatus;
import com.example.payment.domain.model.marketplace.MarketplaceCheckoutType;
import com.example.payment.domain.model.marketplace.MarketplaceListing;
import com.example.payment.domain.model.marketplace.RaffleCheckoutStatus;
import com.example.payment.domain.model.marketplace.RaffleWinner;
import com.example.payment.domain.model.marketplace.SaleEvent;
import com.example.payment.domain.model.marketplace.SaleEventStatus;
import com.example.payment.domain.model.marketplace.SaleType;
import com.example.payment.domain.repository.AuctionSettlementRepository;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.MarketplaceListingRepository;
import com.example.payment.domain.repository.RaffleWinnerRepository;
import com.example.payment.domain.repository.SaleEventRepository;
import com.example.payment.domain.repository.TossPaymentIntentRepository;
import com.example.payment.infrastructure.gateway.TossPaymentsProperties;
import com.example.payment.infrastructure.security.CommerceActor;
import com.example.payment.infrastructure.util.IdGenerator;
import com.example.payment.presentation.dto.request.CompleteReservationRequest;
import com.example.payment.presentation.dto.request.MarketplaceCheckoutRequest;
import com.example.payment.presentation.dto.request.TossPaymentConfirmRequest;
import com.example.payment.presentation.dto.response.CompleteReservationResponse;
import com.example.payment.presentation.dto.response.TossPaymentIntentResponse;
import tools.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class TossPaymentIntentService {

    private static final int INTENT_TTL_MINUTES = 10;
    private static final Set<SaleType> DIRECT_CHECKOUT_TYPES = Set.of(SaleType.FIXED_PRICE, SaleType.DROP);
    private static final Set<String> ACTIVE_INTENT_STATUSES = Set.of("READY", "AUTHENTICATED", "WAITING_FOR_DEPOSIT", "PENDING", "UNKNOWN");
    private static final DefaultRedisScript<Long> RELEASE_LOCK_SCRIPT = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    private final TossPaymentIntentRepository repository;
    private final CheckoutPricingService checkoutPricingService;
    private final CompleteReservationGateway completeReservationGateway;
    private final SaleEventRepository saleEventRepository;
    private final MarketplaceListingRepository marketplaceListingRepository;
    private final InventoryRepository inventoryRepository;
    private final InventoryHoldService inventoryHoldService;
    private final CommercePolicyService commercePolicyService;
    private final RaffleWinnerRepository raffleWinnerRepository;
    private final AuctionSettlementRepository auctionSettlementRepository;
    private final MarketplaceOrderService marketplaceOrderService;
    private final ShippingAddressService shippingAddressService;
    private final TicketingService ticketingService;
    private final TossPaymentsProperties tossProperties;
    private final ObjectMapper objectMapper;
    private final TossIntentStateWriter stateWriter;
    private final RedisTemplate<String, Object> redisTemplate;
    private final CheckoutRedirectPolicy redirectPolicy;
    private com.example.payment.infrastructure.gateway.TossPaymentsGateway tossPaymentsGateway;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setTossPaymentsGateway(com.example.payment.infrastructure.gateway.TossPaymentsGateway tossPaymentsGateway) {
        this.tossPaymentsGateway = tossPaymentsGateway;
    }

    /**
     * 결제창을 열 수 있는 상태인지 먼저 확인한다.
     *
     * 키 문제를 여기서 막지 않으면 재고를 선점하고 주문을 만든 뒤에야
     * 결제 단계에서 실패하고, 사용자는 브라우저에서 Toss SDK의 내부 오류만
     * 보게 된다. 어느 쪽이든 원인을 알기 어렵다.
     */
    private void requirePaymentWindowClientKey() {
        String problem = tossProperties.clientKeyProblem();
        if (problem != null) {
            throw new MarketplaceCheckoutException(HttpStatus.SERVICE_UNAVAILABLE, problem);
        }
    }

    /** 꺼 둔 결제수단은 재고와 좌석을 잡기 전에 거절한다. */
    private void requireEnabledPaymentMethod(String paymentMethod) {
        String problem = tossProperties.paymentMethodProblem(paymentMethod);
        if (problem != null) {
            throw new MarketplaceCheckoutException(HttpStatus.BAD_REQUEST, "VIRTUAL_ACCOUNT_DISABLED", problem);
        }
    }

    /**
     * 마켓플레이스 재고는 판매 이벤트 결제로만 판다.
     *
     * 판매자 리스팅은 초안 단계부터 상품과 재고를 만들고, productId는 공개
     * 이벤트 응답에 노출된다. 일반 결제 경로가 그 상품을 받으면 검수 상태,
     * 판매 기간, 판매 방식, 자기 거래·구매 한도를 모두 건너뛰고, 결제가
     * 끝나도 마켓플레이스 주문과 판매자 정산이 생기지 않는다.
     */
    private void requireNonMarketplaceProduct(String productId) {
        if (hasText(productId) && marketplaceListingRepository.existsByProductId(productId)) {
            throw new MarketplaceCheckoutException(
                    HttpStatus.CONFLICT,
                    "MARKETPLACE_CHECKOUT_REQUIRED",
                    "마켓플레이스 상품은 판매 이벤트 결제로만 구매할 수 있습니다."
            );
        }
    }

    @Transactional
    public TossPaymentIntentResponse createIntent(CompleteReservationRequest request) {
        requirePaymentWindowClientKey();
        requireNonMarketplaceProduct(request.getProductId());
        checkoutPricingService.applyProductPrice(request, true);
        request.setShippingInfo(shippingAddressService.resolveShippingInfo(request.getCustomerId(), request.getShippingInfo()));
        String requestHash = requestHash(request);

        TossPaymentIntent existing = repository.findByIdempotencyKey(request.getIdempotencyKey()).orElse(null);
        if (existing != null) {
            if (!existing.getRequestHash().equals(requestHash)) {
                throw new IdempotencyConflictException("IDEMPOTENCY_KEY_CONFLICT");
            }
            return toResponse(existing);
        }
        requireEnabledPaymentMethod(request.getPaymentInfo().getPaymentMethod());

        String intentId = "TOSS-INTENT-" + IdGenerator.generateEventId();
        TossPaymentIntent intent = TossPaymentIntent.builder()
                .intentId(intentId)
                .orderId(IdGenerator.generateOrderId())
                .idempotencyKey(request.getIdempotencyKey())
                .requestHash(requestHash)
                .customerId(request.getCustomerId())
                .productId(request.getProductId())
                .quantity(request.getQuantity())
                .amount(request.getPaymentInfo().getAmount())
                .currency(request.getPaymentInfo().getCurrency())
                .paymentMethod(defaultText(request.getPaymentInfo().getPaymentMethod(), "CREDIT_CARD"))
                .orderName(orderName(request))
                .customerKey(customerKey(request.getCustomerId()))
                .merchantId(request.getPaymentInfo().getMerchantId())
                .clientId(request.getClientId())
                .seatId(request.getSeatId())
                .status("READY")
                .successUrl(successUrl(request, intentId))
                .failUrl(failUrl(request, intentId))
                .expiresAt(LocalDateTime.now().plusMinutes(INTENT_TTL_MINUTES))
                .createdAt(LocalDateTime.now())
                .build();
        applyShippingSnapshot(intent, request.getShippingInfo());
        try {
            return toResponse(repository.save(intent));
        } catch (DataIntegrityViolationException race) {
            TossPaymentIntent raced = repository.findByIdempotencyKey(request.getIdempotencyKey())
                    .orElseThrow(() -> race);
            if (!raced.getRequestHash().equals(requestHash)) {
                throw new IdempotencyConflictException("IDEMPOTENCY_KEY_CONFLICT");
            }
            return toResponse(raced);
        }
    }

    @Transactional
    public TossPaymentIntentResponse createMarketplaceIntent(String eventId,
                                                             MarketplaceCheckoutType checkoutType,
                                                             CommerceActor actor,
                                                             MarketplaceCheckoutRequest request) {
        requirePaymentWindowClientKey();
        request.setCustomerId(actor.customerId());
        SaleEvent event = saleEventRepository.findByIdForUpdate(eventId)
                .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.NOT_FOUND, "Sale event not found: " + eventId));
        MarketplaceListing listing = marketplaceListingRepository.findById(event.getListingId())
                .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.NOT_FOUND, "Listing not found: " + event.getListingId()));
        commercePolicyService.requireTradeAllowed(event, actor, "CHECKOUT");
        request.setShippingInfo(ticketingService.isDigitalTicket(listing)
                ? null
                : shippingAddressService.resolveShippingInfo(request.getCustomerId(), request.getShippingInfo()));

        TossPaymentIntent existing = repository.findByIdempotencyKey(request.getIdempotencyKey()).orElse(null);
        if (existing == null) {
            requireEnabledPaymentMethod(request.getPaymentInfo().getPaymentMethod());
        }
        if (existing == null && checkoutType == MarketplaceCheckoutType.DIRECT) {
            commercePolicyService.requireDirectPurchaseCapacity(event, actor, request.getQuantity());
        }
        MarketplaceIntentPrice price = marketplaceIntentPrice(event, listing, checkoutType, request, existing == null);
        CompleteReservationRequest completeRequest = toCompleteReservationRequest(event, listing, request, price);
        String requestHash = requestHash(completeRequest, Map.of(
                "saleEventId", event.getSaleEventId(),
                "listingId", listing.getListingId(),
                "marketplaceCheckoutType", checkoutType.name(),
                "marketplaceSourceId", price.sourceId()
        ));

        if (existing != null) {
            if (!existing.getRequestHash().equals(requestHash)) {
                throw new IdempotencyConflictException("IDEMPOTENCY_KEY_CONFLICT");
            }
            return toResponse(existing);
        }

        if (checkoutType == MarketplaceCheckoutType.DIRECT) {
            ticketingService.validateAndExtendCheckoutHold(
                    event,
                    listing,
                    request.getCustomerId(),
                    request.getSeatId(),
                    request.getQuantity()
            );
        }

        String intentId = "TOSS-INTENT-" + IdGenerator.generateEventId();
        // 재고를 잡기 전에 돌아갈 주소부터 확인한다.
        String successUrl = successUrl(completeRequest, intentId);
        String failUrl = failUrl(completeRequest, intentId);
        LocalDateTime intentExpiresAt = LocalDateTime.now().plusMinutes(INTENT_TTL_MINUTES);
        String inventoryReservationId = price.inventoryReservationId();
        if (checkoutType == MarketplaceCheckoutType.DIRECT) {
            inventoryReservationId = "INTENT-HOLD-" + intentId;
            try {
                inventoryHoldService.hold(
                        inventoryReservationId,
                        event.getProductId(),
                        actor.customerId(),
                        request.getQuantity(),
                        intentExpiresAt,
                        "DIRECT_INTENT",
                        "TOSS_INTENT",
                        intentId,
                        hasText(request.getSeatId()) ? request.getSeatId() : null
                );
            } catch (InventoryHoldService.SeatAlreadyReservedException taken) {
                throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "SEAT_ALREADY_RESERVED", "이미 다른 결제에 묶인 좌석입니다.");
            } catch (InventoryHoldService.InsufficientInventoryException unavailable) {
                throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "SOLD_OUT", "판매 가능한 재고가 없습니다.");
            }
            completeRequest.setInventoryReservationId(inventoryReservationId);
        }
        TossPaymentIntent intent = TossPaymentIntent.builder()
                .intentId(intentId)
                .orderId(IdGenerator.generateOrderId())
                .idempotencyKey(request.getIdempotencyKey())
                .requestHash(requestHash)
                .customerId(request.getCustomerId())
                .productId(event.getProductId())
                .quantity(request.getQuantity())
                .amount(completeRequest.getPaymentInfo().getAmount())
                .currency(completeRequest.getPaymentInfo().getCurrency())
                .paymentMethod(defaultText(request.getPaymentInfo().getPaymentMethod(), "CREDIT_CARD"))
                .orderName(completeRequest.getPaymentInfo().getOrderName())
                .customerKey(customerKey(request.getCustomerId()))
                .merchantId(event.getSellerId())
                .clientId(completeRequest.getClientId())
                .seatId(request.getSeatId())
                .saleEventId(event.getSaleEventId())
                .listingId(listing.getListingId())
                .marketplaceCheckoutType(checkoutType.name())
                .marketplaceSourceId(price.sourceId())
                .inventoryReservationId(inventoryReservationId)
                .status("READY")
                .successUrl(successUrl)
                .failUrl(failUrl)
                .expiresAt(intentExpiresAt)
                .createdAt(LocalDateTime.now())
                .build();
        applyShippingSnapshot(intent, completeRequest.getShippingInfo());
        if (inventoryReservationId != null) {
            inventoryHoldService.claim(
                    inventoryReservationId,
                    intentId,
                    event.getProductId(),
                    request.getCustomerId(),
                    request.getQuantity()
            );
        }
        try {
            return toResponse(repository.save(intent));
        } catch (DataIntegrityViolationException race) {
            TossPaymentIntent raced = repository.findByIdempotencyKey(request.getIdempotencyKey())
                    .orElseThrow(() -> race);
            if (!raced.getRequestHash().equals(requestHash)) {
                throw new IdempotencyConflictException("IDEMPOTENCY_KEY_CONFLICT");
            }
            return toResponse(raced);
        }
    }

    public CompleteReservationResponse confirm(TossPaymentConfirmRequest request) {
        TossPaymentIntent intent = repository.findById(request.getIntentId())
                .orElseThrow(() -> new IllegalArgumentException("TOSS_PAYMENT_INTENT_NOT_FOUND"));

        validateConfirm(request, intent);
        if ("WAITING_FOR_DEPOSIT".equals(intent.getStatus())) {
            return recoverIntent(intent);
        }
        if (hasText(intent.getResponseBody())) return readResponse(intent.getResponseBody());
        if (hasText(intent.getWorkflowId())) return getIntentStatus(intent.getIntentId());
        // 차단 이전에 만들어진 일반 intent도 Toss 승인 전에 막는다.
        if (!hasText(intent.getMarketplaceCheckoutType())) {
            requireNonMarketplaceProduct(intent.getProductId());
        }
        // 설정을 끄기 전에 만든 intent로도 계좌를 새로 발급하지 않는다. 이미 승인을 요청한 건은 그대로 이어 간다.
        if (!hasText(intent.getPaymentKey())) {
            requireEnabledPaymentMethod(intent.getPaymentMethod());
        }

        boolean isLockRequired = "RAFFLE_WINNER".equals(intent.getMarketplaceCheckoutType())
                || "AUCTION_WINNER".equals(intent.getMarketplaceCheckoutType());
        String lockKey = isLockRequired ? "lock:checkout:" + intent.getMarketplaceSourceId() : null;
        String lockOwner = isLockRequired ? UUID.randomUUID().toString() : null;

        if (isLockRequired) {
            boolean acquired = false;
            for (int i = 0; i < 5; i++) {
                Boolean success = redisTemplate.opsForValue().setIfAbsent(lockKey, lockOwner, Duration.ofSeconds(30));
                if (Boolean.TRUE.equals(success)) {
                    acquired = true;
                    break;
                }
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "결제 처리 중 인터럽트가 발생했습니다.");
                }
            }
            if (!acquired) {
                throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "현재 다른 결제 요청이 처리 중입니다. 잠시 후 다시 시도해 주세요.");
            }
        }

        try {
            if (isLockRequired) {
                if ("RAFFLE_WINNER".equals(intent.getMarketplaceCheckoutType())) {
                    RaffleWinner winner = raffleWinnerRepository.findById(intent.getMarketplaceSourceId())
                            .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.NOT_FOUND, "Raffle winner not found."));
                    if (winner.getCheckoutStatus() != RaffleCheckoutStatus.PENDING) {
                        throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "이미 결제 완료되었거나 만료된 당첨권입니다.");
                    }
                } else if ("AUCTION_WINNER".equals(intent.getMarketplaceCheckoutType())) {
                    AuctionSettlement settlement = auctionSettlementRepository.findById(intent.getMarketplaceSourceId())
                            .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.NOT_FOUND, "Auction settlement not found."));
                    if (settlement.getStatus() != AuctionSettlementStatus.AWAITING_PAYMENT) {
                        throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "이미 결제 완료되었거나 취소된 낙찰건입니다.");
                    }
                }
            }

            if (intent.getResponseBody() != null && !intent.getResponseBody().isBlank()) {
                return readResponse(intent.getResponseBody());
            }

            if (hasText(intent.getWorkflowId())) {
                CompleteReservationResponse response = refreshWorkflowStatus(intent);
                if (response != null) {
                    persistTerminalResponse(intent, response);
                    recordMarketplaceCheckout(intent, response);
                    stateWriter.recordResponse(intent.getIntentId(), response);
                    return response;
                }
            }

            intent = stateWriter.authenticate(request);

            if ("VIRTUAL_ACCOUNT".equalsIgnoreCase(intent.getPaymentMethod()) && tossPaymentsGateway != null) {
            com.example.payment.application.dto.PaymentGatewayResult vaResult = tossPaymentsGateway.processPayment(
                    com.example.payment.application.dto.PaymentGatewayRequest.builder()
                            .paymentId(intent.getOrderId())
                            .idempotencyKey(intent.getIdempotencyKey() + ":va-issue")
                            .customerId(intent.getCustomerId())
                            .amount(intent.getAmount())
                            .currency(intent.getCurrency())
                            .method(intent.getPaymentMethod())
                            .orderName(intent.getOrderName())
                            .tossPaymentKey(intent.getPaymentKey())
                            .tossOrderId(intent.getOrderId())
                            .tossIntentId(intent.getIntentId())
                            .build()
            );
            if (vaResult != null
                    && vaResult.observation() == com.example.payment.application.dto.PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT) {
                return persistWaitingForDeposit(intent, vaResult);
            }
        }
        CompleteReservationRequest completeRequest = toCompleteReservationRequest(intent);
            CompleteReservationResponse response = completeReservationGateway.processCompleteReservation(completeRequest);

            intent.setWorkflowId(response.getWorkflowId());
            intent.setStatus(response.getStatus());
            persistTerminalResponse(intent, response);
            recordMarketplaceCheckout(intent, response);
            stateWriter.recordResponse(intent.getIntentId(), response);
            return response;
        } finally {
            if (isLockRequired) {
                redisTemplate.execute(RELEASE_LOCK_SCRIPT, List.of(lockKey), lockOwner);
            }
        }
    }

    @Transactional
    public TossPaymentIntentResponse cancelReadyIntent(String intentId) {
        TossPaymentIntent intent = stateWriter.cancelReady(intentId);
        if (intent.getInventoryReservationId() != null) {
            inventoryHoldService.release(intent.getInventoryReservationId(), "CANCELLED");
        }
        ticketingService.completeCheckout(intent.getSaleEventId(), intent.getSeatId(), intent.getCustomerId());
        return toResponse(intent);
    }

    public CompleteReservationResponse getIntentStatus(String intentId) {
        TossPaymentIntent intent = repository.findById(intentId)
                .orElseThrow(() -> new IllegalArgumentException("TOSS_PAYMENT_INTENT_NOT_FOUND"));
        if (hasText(intent.getResponseBody())) return readResponse(intent.getResponseBody());
        CompleteReservationResponse response = recoverIntent(intent);
        if (response != null) return response;
        return CompleteReservationResponse.builder().workflowId(intent.getWorkflowId())
                .status(Set.of("FAILED", "CANCELLED", "CANCELED").contains(intent.getStatus()) ? intent.getStatus() : "PENDING")
                .phase("READY".equals(intent.getStatus()) ? "AWAITING_AUTHENTICATION" : "PAYMENT_RECONCILING")
                .retryAfterSeconds(5).message("Transaction verification is in progress").build();
    }

    public int reconcileRecoverableIntents(LocalDateTime cutoff) {
        List<TossPaymentIntent> intents = repository.findRecoverableIntents(
                Set.of("AUTHENTICATED", "WAITING_FOR_DEPOSIT", "PENDING", "UNKNOWN"),
                cutoff
        );
        int recovered = 0;
        for (TossPaymentIntent intent : intents) {
            CompleteReservationResponse response = recoverIntent(intent);
            if (response != null) {
                recovered++;
            }
        }
        return recovered;
    }

    @Transactional
    public void recordWaitingForDepositFromProvider(com.example.payment.application.dto.PaymentGatewayResult observed) {
        if (observed == null) {
            return;
        }
        TossPaymentIntent intent = hasText(observed.getTransactionId())
                ? repository.findByPaymentKey(observed.getTransactionId()).orElse(null)
                : null;
        if (intent == null && hasText(observed.getOrderId())) {
            intent = repository.findByOrderId(observed.getOrderId()).orElse(null);
        }
        if (intent != null && !"SUCCESS".equals(intent.getStatus())) {
            persistWaitingForDeposit(intent, observed);
        }
    }

    private CompleteReservationResponse persistWaitingForDeposit(
            TossPaymentIntent intent,
            com.example.payment.application.dto.PaymentGatewayResult result
    ) {
        CompleteReservationResponse waiting = CompleteReservationResponse.waitingForDeposit(
                intent.getInventoryReservationId(),
                intent.getOrderId(),
                null,
                hasText(result.getTransactionId()) ? result.getTransactionId() : intent.getPaymentKey(),
                intent.getProductId(),
                intent.getQuantity(),
                intent.getAmount(),
                intent.getCurrency(),
                result.getVirtualAccountBank(),
                result.getVirtualAccountNumber(),
                result.getVirtualAccountDueDate(),
                result.getDepositorName()
        );
        TossPaymentIntent updated = stateWriter.recordWaitingForDeposit(
                intent.getIntentId(),
                result.getTransactionId(),
                result.getVirtualAccountBank(),
                result.getVirtualAccountNumber(),
                result.getVirtualAccountDueDate(),
                result.getDepositorName(),
                waiting
        );
        return toWaitingForDepositResponse(updated);
    }

    private CompleteReservationResponse toWaitingForDepositResponse(TossPaymentIntent intent) {
        return CompleteReservationResponse.waitingForDeposit(
                intent.getInventoryReservationId(),
                intent.getOrderId(),
                null,
                intent.getPaymentKey(),
                intent.getProductId(),
                intent.getQuantity(),
                intent.getAmount(),
                intent.getCurrency(),
                intent.getVirtualAccountBank(),
                intent.getVirtualAccountNumber(),
                intent.getVirtualAccountDueDate(),
                intent.getDepositorName()
        );
    }

    public CompleteReservationResponse recoverIntentByProviderReference(String paymentKey, String orderId) {
        TossPaymentIntent intent = findIntentByProviderReference(paymentKey, orderId);
        if (!intent.getOrderId().equals(orderId) || !hasText(paymentKey)
                || (intent.getPaymentKey() != null && !intent.getPaymentKey().equals(paymentKey))) {
            throw new IllegalArgumentException("TOSS_PAYMENT_CONFLICT");
        }
        if (intent.getPaymentKey() == null) {
            intent = stateWriter.authenticate(TossPaymentConfirmRequest.builder()
                    .intentId(intent.getIntentId()).orderId(orderId).paymentKey(paymentKey)
                    .amount(intent.getAmount()).build());
        }

        if (intent.getResponseBody() != null && !intent.getResponseBody().isBlank()) {
            return readResponse(intent.getResponseBody());
        }

        CompleteReservationResponse response = recoverIntent(intent);
        if (response != null) {
            return response;
        }
        return CompleteReservationResponse.builder()
                .workflowId(intent.getWorkflowId())
                .status(defaultText(intent.getStatus(), "PENDING"))
                .message("Toss payment intent recovery is pending.")
                .timestamp(LocalDateTime.now())
                .build();
    }

    private CompleteReservationResponse recoverIntent(TossPaymentIntent intent) {
        if ("WAITING_FOR_DEPOSIT".equals(intent.getStatus())) {
            if (tossPaymentsGateway != null && hasText(intent.getPaymentKey())) {
                com.example.payment.application.dto.PaymentGatewayResult observed =
                        tossPaymentsGateway.getPaymentStatus(intent.getPaymentKey());
                if (observed != null
                        && observed.observation() == com.example.payment.application.dto.PaymentGatewayResult.Observation.WAITING_FOR_DEPOSIT) {
                    return persistWaitingForDeposit(intent, observed);
                }
                if (observed != null
                        && observed.observation() == com.example.payment.application.dto.PaymentGatewayResult.Observation.REJECTED) {
                    return CompleteReservationResponse.builder()
                            .status("CANCELLED")
                            .phase("CANCELLED")
                            .message(observed.getErrorMessage())
                            .build();
                }
                if (observed == null
                        || observed.observation() != com.example.payment.application.dto.PaymentGatewayResult.Observation.APPROVED) {
                    return toWaitingForDepositResponse(intent);
                }
            } else {
                return toWaitingForDepositResponse(intent);
            }
        }
        CompleteReservationResponse response = null;
        if (hasText(intent.getWorkflowId())) {
            response = refreshWorkflowStatus(intent);
        } else if (hasText(intent.getPaymentKey())) {
            response = completeReservationGateway.processCompleteReservation(toCompleteReservationRequest(intent));
            intent.setWorkflowId(response.getWorkflowId());
            intent.setStatus(response.getStatus());
        }
        if (response == null) {
            return null;
        }
        persistTerminalResponse(intent, response);
        recordMarketplaceCheckout(intent, response);
        stateWriter.recordResponse(intent.getIntentId(), response);
        return response;
    }

    private TossPaymentIntent findIntentByProviderReference(String paymentKey, String orderId) {
        if (hasText(paymentKey)) {
            java.util.Optional<TossPaymentIntent> byPaymentKey = repository.findByPaymentKey(paymentKey);
            if (byPaymentKey.isPresent()) {
                return byPaymentKey.get();
            }
        }
        if (hasText(orderId)) {
            return repository.findByOrderId(orderId)
                    .orElseThrow(() -> new IllegalArgumentException("TOSS_PAYMENT_INTENT_NOT_FOUND"));
        }
        throw new IllegalArgumentException("TOSS_PAYMENT_REFERENCE_REQUIRED");
    }

    private void validateConfirm(TossPaymentConfirmRequest request, TossPaymentIntent intent) {
        if (!intent.getOrderId().equals(request.getOrderId())) {
            throw new IllegalArgumentException("TOSS_PAYMENT_CONFLICT");
        }
        if (intent.getPaymentKey() != null && !intent.getPaymentKey().equals(request.getPaymentKey())) {
            throw new IllegalArgumentException("TOSS_PAYMENT_CONFLICT");
        }
        if (!hasText(intent.getPaymentKey()) && LocalDateTime.now().isAfter(intent.getExpiresAt())) {
            throw new IllegalArgumentException("TOSS_PAYMENT_INTENT_EXPIRED");
        }
        if (money(intent.getAmount()).compareTo(money(request.getAmount())) != 0) {
            throw new AmountMismatchException("AMOUNT_MISMATCH: expected " + intent.getAmount() + " but Toss returned " + request.getAmount());
        }
    }

    private CompleteReservationRequest toCompleteReservationRequest(TossPaymentIntent intent) {
        return CompleteReservationRequest.builder()
                .productId(intent.getProductId())
                .customerId(intent.getCustomerId())
                .quantity(intent.getQuantity())
                .clientId(intent.getClientId())
                .seatId(intent.getSeatId())
                .idempotencyKey(intent.getIdempotencyKey())
                .correlationId("TOSS-" + intent.getIntentId())
                .inventoryReservationId(intent.getInventoryReservationId())
                .shippingInfo(shippingInfo(intent))
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                        .amount(intent.getAmount())
                        .currency(intent.getCurrency())
                        .paymentMethod(intent.getPaymentMethod())
                        .merchantId(intent.getMerchantId())
                        .orderName(intent.getOrderName())
                        .tossPaymentKey(intent.getPaymentKey())
                        .tossOrderId(intent.getOrderId())
                        .tossIntentId(intent.getIntentId())
                        .build())
                .build();
    }

    private CompleteReservationRequest toCompleteReservationRequest(SaleEvent event,
                                                                    MarketplaceListing listing,
                                                                    MarketplaceCheckoutRequest request,
                                                                    MarketplaceIntentPrice price) {
        return CompleteReservationRequest.builder()
                .productId(event.getProductId())
                .customerId(request.getCustomerId())
                .quantity(request.getQuantity())
                .clientId(defaultText(request.getClientId(), price.clientId()))
                .seatId(request.getSeatId())
                .idempotencyKey(request.getIdempotencyKey())
                .correlationId(request.getCorrelationId())
                .inventoryReservationId(price.inventoryReservationId())
                .shippingInfo(request.getShippingInfo())
                .paymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                        .amount(price.amount())
                        .currency("KRW")
                        .paymentMethod(request.getPaymentInfo().getPaymentMethod())
                        .merchantId(event.getSellerId())
                        .orderName(price.orderName(listing))
                        .successUrl(request.getPaymentInfo().getSuccessUrl())
                        .failUrl(request.getPaymentInfo().getFailUrl())
                        .cancelUrl(request.getPaymentInfo().getCancelUrl())
                        .build())
                .build();
    }

    private MarketplaceCheckoutRequest toMarketplaceCheckoutRequest(TossPaymentIntent intent) {
        MarketplaceCheckoutRequest request = new MarketplaceCheckoutRequest();
        request.setCustomerId(intent.getCustomerId());
        request.setQuantity(intent.getQuantity());
        request.setIdempotencyKey(intent.getIdempotencyKey());
        request.setClientId(intent.getClientId());
        request.setSeatId(intent.getSeatId());
        request.setPaymentInfo(CompleteReservationRequest.PaymentInfo.builder()
                .amount(intent.getAmount())
                .currency(intent.getCurrency())
                .paymentMethod(intent.getPaymentMethod())
                .merchantId(intent.getMerchantId())
                .orderName(intent.getOrderName())
                .successUrl(intent.getSuccessUrl())
                .failUrl(intent.getFailUrl())
                .tossPaymentKey(intent.getPaymentKey())
                .tossOrderId(intent.getOrderId())
                .tossIntentId(intent.getIntentId())
                .build());
        request.setShippingInfo(shippingInfo(intent));
        return request;
    }

    private MarketplaceIntentPrice marketplaceIntentPrice(SaleEvent event,
                                                          MarketplaceListing listing,
                                                          MarketplaceCheckoutType checkoutType,
                                                          MarketplaceCheckoutRequest request,
                                                          boolean enforceNewIntentCapacity) {
        requireActiveListing(listing);
        if (checkoutType == MarketplaceCheckoutType.DIRECT) {
            validateDirectCheckout(event, request.getQuantity(), enforceNewIntentCapacity);
            BigDecimal amount = money(event.getPrice()).multiply(BigDecimal.valueOf(request.getQuantity()));
            requireClientAmountMatches(request, amount);
            return new MarketplaceIntentPrice(amount, event.getSaleEventId(), "marketplace", listing.getTitle(), null);
        }
        if (checkoutType == MarketplaceCheckoutType.RAFFLE_WINNER) {
            if (request.getQuantity() != 1) {
                throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "Raffle winner checkout quantity must be 1.");
            }
            RaffleWinner winner = validateRaffleWinnerCheckout(event, request.getCustomerId(), enforceNewIntentCapacity);
            BigDecimal amount = money(event.getPrice()).multiply(BigDecimal.valueOf(request.getQuantity()));
            requireClientAmountMatches(request, amount);
            return new MarketplaceIntentPrice(
                    amount,
                    winner.getWinnerId(),
                    "marketplace-raffle",
                    "Raffle winner checkout",
                    winner.getInventoryReservationId()
            );
        }
        if (checkoutType == MarketplaceCheckoutType.AUCTION_WINNER) {
            AuctionSettlement settlement = auctionSettlementRepository
                    .findFirstBySaleEventIdAndCustomerIdAndStatusOrderByOfferSequenceDesc(
                            event.getSaleEventId(),
                            request.getCustomerId(),
                            AuctionSettlementStatus.AWAITING_PAYMENT
                    )
                    .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.FORBIDDEN, "Only the winning auction bidder can checkout."));
            if (request.getQuantity() != 1) {
                throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "Auction winner checkout quantity must be 1.");
            }
            validateAuctionSettlementPaymentWindow(settlement);
            if (settlement.getInventoryReservationId() == null) {
                throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "AUCTION_INVENTORY_ALLOCATION_MISSING");
            }
            if (enforceNewIntentCapacity) {
                ensureNoActiveCheckoutIntent(settlement.getSettlementId());
            }
            requireClientAmountMatches(request, settlement.getAmount());
            return new MarketplaceIntentPrice(
                    money(settlement.getAmount()),
                    settlement.getSettlementId(),
                    "marketplace-auction",
                    "Auction winner checkout",
                    settlement.getInventoryReservationId()
            );
        }
        throw new MarketplaceCheckoutException(HttpStatus.BAD_REQUEST, "Unsupported marketplace checkout type: " + checkoutType);
    }

    private void validateDirectCheckout(SaleEvent event, Integer quantity, boolean enforceNewIntentCapacity) {
        if (event.getStatus() != SaleEventStatus.LIVE) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "Sale event is not live.");
        }
        if (!DIRECT_CHECKOUT_TYPES.contains(event.getSaleType())) {
            throw new MarketplaceCheckoutException(
                    HttpStatus.CONFLICT,
                    "This sale type requires a dedicated winner or bid checkout flow: " + event.getSaleType()
            );
        }
        validateEventWindow(event);
        requireAvailableInventory(event, quantity, enforceNewIntentCapacity);
    }

    private RaffleWinner validateRaffleWinnerCheckout(SaleEvent event, String customerId, boolean enforceNewIntentCapacity) {
        if (event.getSaleType() != SaleType.RAFFLE) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "Sale event is not a raffle.");
        }
        RaffleWinner winner = raffleWinnerRepository.findBySaleEventIdAndCustomerId(event.getSaleEventId(), customerId)
                .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.FORBIDDEN, "Only selected raffle winners can checkout."));
        if (winner.getCheckoutStatus() != RaffleCheckoutStatus.PENDING) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "Raffle winner checkout is already processed.");
        }
        if (winner.getInventoryReservationId() == null) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "RAFFLE_INVENTORY_ALLOCATION_MISSING");
        }
        validateRaffleWinnerPaymentWindow(winner);
        if (enforceNewIntentCapacity) {
            ensureNoActiveCheckoutIntent(winner.getWinnerId());
        }
        return winner;
    }

    private void validateEventWindow(SaleEvent event) {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (event.getStartsAt() != null && event.getStartsAt().isAfter(now)) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "Sale event has not started.");
        }
        if (event.getEndsAt() != null && !event.getEndsAt().isAfter(now)) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "Sale event has ended.");
        }
    }

    private void requireActiveListing(MarketplaceListing listing) {
        if (listing.getStatus() != ListingStatus.ACTIVE) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "Listing is not active.");
        }
    }

    private void requireAvailableInventory(SaleEvent event, Integer quantity, boolean includeActiveIntents) {
        if (quantity == null || quantity <= 0) {
            throw new MarketplaceCheckoutException(HttpStatus.BAD_REQUEST, "quantity must be greater than 0.");
        }
        Inventory inventory = inventoryRepository.findByIdForUpdate(event.getProductId())
                .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.NOT_FOUND, "Inventory not found for product: " + event.getProductId()));
        int eventStockLimit = event.getStockQuantity() != null
                ? Math.min(event.getStockQuantity(), inventory.getAvailableQuantity())
                : inventory.getAvailableQuantity();
        if (eventStockLimit < quantity) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "SOLD_OUT");
        }
    }

    private void ensureNoActiveCheckoutIntent(String sourceId) {
        long activeCount = repository.countActiveMarketplaceSource(
                sourceId,
                ACTIVE_INTENT_STATUSES,
                LocalDateTime.now()
        );
        if (activeCount > 0) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "CHECKOUT_ALREADY_IN_PROGRESS");
        }
    }

    private void validateRaffleWinnerPaymentWindow(RaffleWinner winner) {
        if (winner.getCheckoutExpiresAt() != null
                && !winner.getCheckoutExpiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "RAFFLE_WINNER_CHECKOUT_EXPIRED");
        }
    }

    private void validateAuctionSettlementPaymentWindow(AuctionSettlement settlement) {
        if (settlement.getCheckoutExpiresAt() != null
                && !settlement.getCheckoutExpiresAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            throw new MarketplaceCheckoutException(HttpStatus.CONFLICT, "AUCTION_WINNER_CHECKOUT_EXPIRED");
        }
    }

    private void requireClientAmountMatches(MarketplaceCheckoutRequest request, BigDecimal expectedAmount) {
        BigDecimal clientAmount = request.getPaymentInfo().getAmount();
        if (clientAmount != null && money(clientAmount).compareTo(money(expectedAmount)) != 0) {
            throw new AmountMismatchException(
                    "AMOUNT_MISMATCH: expected " + money(expectedAmount) + " KRW but client sent " + clientAmount
            );
        }
    }

    private void recordMarketplaceCheckout(TossPaymentIntent intent, CompleteReservationResponse response) {
        if (intent.getMarketplaceCheckoutType() == null || intent.getMarketplaceCheckoutType().isBlank()) {
            return;
        }
        if (!"SUCCESS".equals(response.getStatus())) {
            return;
        }

        SaleEvent event = saleEventRepository.findById(intent.getSaleEventId())
                .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.NOT_FOUND, "Sale event not found: " + intent.getSaleEventId()));
        MarketplaceListing listing = marketplaceListingRepository.findById(intent.getListingId())
                .orElseThrow(() -> new MarketplaceCheckoutException(HttpStatus.NOT_FOUND, "Listing not found: " + intent.getListingId()));
        MarketplaceCheckoutType checkoutType = MarketplaceCheckoutType.valueOf(intent.getMarketplaceCheckoutType());

        marketplaceOrderService.recordCheckout(
                event,
                listing,
                toMarketplaceCheckoutRequest(intent),
                response,
                checkoutType,
                intent.getMarketplaceSourceId(),
                intent.getAmount()
        );
        ticketingService.completeCheckout(intent.getSaleEventId(), intent.getSeatId(), intent.getCustomerId());

        if (checkoutType == MarketplaceCheckoutType.RAFFLE_WINNER) {
            raffleWinnerRepository.findById(intent.getMarketplaceSourceId()).ifPresent(winner -> {
                winner.setCheckoutStatus(RaffleCheckoutStatus.COMPLETED);
                winner.setCheckoutCompletedAt(LocalDateTime.now());
                raffleWinnerRepository.save(winner);
            });
        }
        if (checkoutType == MarketplaceCheckoutType.AUCTION_WINNER) {
            auctionSettlementRepository.findById(intent.getMarketplaceSourceId()).ifPresent(settlement -> {
                settlement.setStatus(AuctionSettlementStatus.PAID);
                settlement.setPaidAt(LocalDateTime.now());
                auctionSettlementRepository.save(settlement);
            });
        }
    }

    private TossPaymentIntentResponse toResponse(TossPaymentIntent intent) {
        return TossPaymentIntentResponse.builder()
                .intentId(intent.getIntentId())
                .orderId(intent.getOrderId())
                .orderName(intent.getOrderName())
                .amount(intent.getAmount())
                .currency(intent.getCurrency())
                .customerKey(intent.getCustomerKey())
                .clientKey(tossProperties.getClientKey())
                .successUrl(intent.getSuccessUrl())
                .failUrl(intent.getFailUrl())
                .status(intent.getStatus())
                .paymentMethod(intent.getPaymentMethod())
                .virtualAccountBank(intent.getVirtualAccountBank())
                .virtualAccountNumber(intent.getVirtualAccountNumber())
                .virtualAccountDueDate(intent.getVirtualAccountDueDate())
                .depositorName(intent.getDepositorName())
                .expiresAt(intent.getExpiresAt())
                .build();
    }

    private void applyShippingSnapshot(TossPaymentIntent intent, CompleteReservationRequest.ShippingInfo shippingInfo) {
        if (shippingInfo == null) {
            return;
        }
        intent.setShippingAddressId(shippingInfo.getAddressId());
        intent.setShippingRecipientName(shippingInfo.getRecipientName());
        intent.setShippingContactPhone(shippingInfo.getContactPhone());
        intent.setShippingPostalCode(shippingInfo.getPostalCode());
        intent.setShippingAddress(shippingInfo.getAddress());
        intent.setShippingMethod(shippingInfo.getMethod());
        intent.setShippingMemo(shippingInfo.getSpecialInstructions());
    }

    private CompleteReservationRequest.ShippingInfo shippingInfo(TossPaymentIntent intent) {
        if (!hasText(intent.getShippingAddressId())
                && !hasText(intent.getShippingAddress())
                && !hasText(intent.getShippingContactPhone())) {
            return null;
        }
        return CompleteReservationRequest.ShippingInfo.builder()
                .addressId(intent.getShippingAddressId())
                .recipientName(intent.getShippingRecipientName())
                .postalCode(intent.getShippingPostalCode())
                .address(intent.getShippingAddress())
                .method(intent.getShippingMethod())
                .specialInstructions(intent.getShippingMemo())
                .contactPhone(intent.getShippingContactPhone())
                .build();
    }

    private CompleteReservationResponse readResponse(String responseBody) {
        try {
            return objectMapper.readValue(responseBody, CompleteReservationResponse.class);
        } catch (Exception e) {
            throw new IllegalStateException("Stored Toss payment response is invalid", e);
        }
    }

    private CompleteReservationResponse refreshWorkflowStatus(TossPaymentIntent intent) {
        CompleteReservationResponse response = completeReservationGateway.getWorkflowStatus(intent.getWorkflowId());
        if (response == null) {
            return null;
        }
        intent.setStatus(response.getStatus());
        if (hasText(response.getWorkflowId())) {
            intent.setWorkflowId(response.getWorkflowId());
        }
        return response;
    }

    private void persistTerminalResponse(TossPaymentIntent intent, CompleteReservationResponse response) {
        if (!isTerminal(response)) {
            intent.setResponseBody(null);
            return;
        }
        try {
            intent.setResponseBody(objectMapper.writeValueAsString(response));
        } catch (Exception e) {
            intent.setResponseBody(null);
        }
    }

    private boolean isTerminal(CompleteReservationResponse response) {
        if (response == null || response.getStatus() == null) {
            return false;
        }
        return switch (response.getStatus()) {
            case "SUCCESS", "FAILED", "CANCELLED", "CANCELED" -> true;
            default -> false;
        };
    }

    private String requestHash(CompleteReservationRequest request) {
        return requestHash(request, Map.of());
    }

    private String requestHash(CompleteReservationRequest request, Map<String, Object> extra) {
        try {
            Map<String, Object> canonical = new LinkedHashMap<>();
            canonical.put("productId", request.getProductId());
            canonical.put("customerId", request.getCustomerId());
            canonical.put("quantity", request.getQuantity());
            canonical.put("clientId", request.getClientId());
            canonical.put("seatId", request.getSeatId());
            canonical.put("inventoryReservationId", request.getInventoryReservationId());
            canonical.put("amount", request.getPaymentInfo().getAmount());
            canonical.put("currency", request.getPaymentInfo().getCurrency());
            canonical.put("paymentMethod", request.getPaymentInfo().getPaymentMethod());
            canonical.put("merchantId", request.getPaymentInfo().getMerchantId());
            CompleteReservationRequest.ShippingInfo shippingInfo = request.getShippingInfo();
            canonical.put("shippingAddressId", shippingInfo != null ? shippingInfo.getAddressId() : null);
            canonical.put("shippingRecipientName", shippingInfo != null ? shippingInfo.getRecipientName() : null);
            canonical.put("shippingPostalCode", shippingInfo != null ? shippingInfo.getPostalCode() : null);
            canonical.put("shippingAddress", shippingInfo != null ? shippingInfo.getAddress() : null);
            canonical.put("shippingContactPhone", shippingInfo != null ? shippingInfo.getContactPhone() : null);
            canonical.putAll(extra);
            byte[] json = objectMapper.writeValueAsBytes(canonical);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(json));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to hash Toss payment intent request", e);
        }
    }

    private String orderName(CompleteReservationRequest request) {
        String requested = request.getPaymentInfo().getOrderName();
        if (requested != null && !requested.isBlank()) {
            return requested.length() > 100 ? requested.substring(0, 100) : requested;
        }
        String fallback = "EverySale " + request.getProductId() + " x " + request.getQuantity();
        return fallback.length() > 100 ? fallback.substring(0, 100) : fallback;
    }

    private String successUrl(CompleteReservationRequest request, String intentId) {
        String value = request.getPaymentInfo().getSuccessUrl();
        return withIntentId(redirectPolicy.requireAllowed(defaultText(value, "/app/?tossResult=success")), intentId);
    }

    private String failUrl(CompleteReservationRequest request, String intentId) {
        String value = request.getPaymentInfo().getFailUrl();
        return withIntentId(redirectPolicy.requireAllowed(defaultText(value, "/app/?tossResult=fail")), intentId);
    }

    private String withIntentId(String url, String intentId) {
        if (url.contains("intentId=")) {
            return url;
        }
        return url + (url.contains("?") ? "&" : "?") + "intentId=" + intentId;
    }

    private String customerKey(String customerId) {
        String normalized = defaultText(customerId, "anonymous").replaceAll("[^A-Za-z0-9_-]", "_");
        return normalized.length() > 50 ? normalized.substring(0, 50) : normalized;
    }

    private BigDecimal money(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value.setScale(2, RoundingMode.HALF_UP);
    }

    private String defaultText(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private record MarketplaceIntentPrice(BigDecimal amount, String sourceId, String clientId,
                                          String orderName, String inventoryReservationId) {
        String orderName(MarketplaceListing listing) {
            String value = orderName == null || orderName.isBlank() ? listing.getTitle() : orderName;
            return value.length() > 100 ? value.substring(0, 100) : value;
        }
    }
}
