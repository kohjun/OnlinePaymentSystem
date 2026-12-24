package com.example.payment.application.service.booking;

import com.example.payment.application.service.merchant.MerchantService;
import com.example.payment.domain.model.booking.BookableOffering;
import com.example.payment.domain.model.booking.BookableSlot;
import com.example.payment.domain.model.booking.SlotSalesStatus;
import com.example.payment.domain.model.booking.SlotSeating;
import com.example.payment.domain.model.inventory.Inventory;
import com.example.payment.domain.model.inventory.Product;
import com.example.payment.domain.repository.BookableOfferingRepository;
import com.example.payment.domain.repository.BookableSlotRepository;
import com.example.payment.domain.repository.BookableSlotRepository.SlotRow;
import com.example.payment.domain.repository.InventoryRepository;
import com.example.payment.domain.repository.ProductRepository;
import com.example.payment.infrastructure.util.ResourceReservationInfrastructureException;
import com.example.payment.infrastructure.util.ResourceReservationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Limit;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 예약 상품과 시간의 등록과 조회.
 *
 * 모든 메서드는 고객사를 인자로 받는다. 값은 API 키에서만 나오며, 다른 고객사의 식별자는 없는 것과 같게 다룬다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BookingCatalogService {

    private static final String PRODUCT_CATEGORY = "BOOKING";

    private final BookableOfferingRepository offerings;
    private final BookableSlotRepository slots;
    private final ProductRepository products;
    private final InventoryRepository inventories;
    private final ResourceReservationService resources;
    private final MerchantService merchants;

    /** @param created 새로 등록했으면 true, 기존 내용을 바꿨으면 false */
    public record Registration<T>(T value, boolean created) {
    }

    /** @param next 다음 페이지가 없으면 null */
    public record SlotPage(List<SlotView> items, PageCursor next) {
    }

    @Transactional
    public Registration<BookableOffering> putOffering(String tenantId, String offeringId, OfferingDefinition definition) {
        offerings.lockRegistration("offering:" + tenantId + "/" + offeringId);
        BookableOffering offering = offerings.findByTenantIdAndOfferingId(tenantId, offeringId).orElse(null);
        boolean created = offering == null;
        Instant now = now();
        if (created) {
            offering = BookableOffering.builder()
                    .tenantId(tenantId).offeringId(offeringId).createdAt(now).build();
        }
        offering.setTitle(definition.title());
        offering.setDescription(definition.description());
        offering.setUpdatedAt(now);
        return new Registration<>(offerings.save(offering), created);
    }

    @Transactional
    public Registration<SlotView> putSlot(String tenantId, String slotId, SlotDefinition definition) {
        requirePayable(tenantId, definition);
        offerings.lockRegistration("slot:" + tenantId + "/" + slotId);
        BookableOffering offering = offerings.findByTenantIdAndOfferingId(tenantId, definition.offeringId())
                .orElseThrow(() -> new ApiProblemException(ApiErrorCode.OFFERING_NOT_FOUND,
                        "예약 상품을 찾을 수 없습니다: " + definition.offeringId()));
        BookableSlot existing = slots.findForUpdate(tenantId, slotId).orElse(null);
        SlotRow row = existing == null
                ? register(tenantId, slotId, offering, definition)
                : replace(existing, offering, definition);
        return new Registration<>(SlotView.of(row, Instant.now()), existing == null);
    }

    /**
     * 사람이 화면에서 고친 내용을 저장한다. 화면에 내용을 띄운 뒤에 다른 사람이나 사업자의 서버가 바꿨으면, 그 변경을
     * 모르고 덮어쓰지 않도록 거절한다.
     *
     * @param seen 고치기 전에 본 {@code updatedAt}. 새로 등록할 때는 null
     * @throws EditConflictException 저장된 내용이 {@code seen}의 내용이 아니다
     */
    @Transactional
    public BookableOffering editOffering(String tenantId, String offeringId, OfferingDefinition definition, Instant seen) {
        offerings.lockRegistration("offering:" + tenantId + "/" + offeringId);
        requireUnchanged(offerings.findByTenantIdAndOfferingId(tenantId, offeringId)
                .map(BookableOffering::getUpdatedAt), seen);
        return putOffering(tenantId, offeringId, definition).value();
    }

    /** {@link #editOffering}처럼 저장한다. */
    @Transactional
    public SlotView editSlot(String tenantId, String slotId, SlotDefinition definition, Instant seen) {
        offerings.lockRegistration("slot:" + tenantId + "/" + slotId);
        requireUnchanged(slots.findForUpdate(tenantId, slotId).map(BookableSlot::getUpdatedAt), seen);
        return putSlot(tenantId, slotId, definition).value();
    }

    /** 고객이 낸 돈이 다른 사업자의 계정으로 들어가지 않게, 결제를 받을 수 없는 고객사는 무료 시간만 판다. */
    private void requirePayable(String tenantId, SlotDefinition definition) {
        if (definition.salesStatus() == SlotSalesStatus.OPEN && definition.unitPrice() > 0
                && !merchants.canTakePayments(tenantId)) {
            String reason = "결제 계정이 연결되지 않아 유료 예약을 받을 수 없습니다. 금액을 0원으로 하거나 판매를 닫아 두세요.";
            throw new ApiProblemException(ApiErrorCode.VALIDATION_FAILED, reason,
                    Map.of("errors", Map.of("unitPrice", reason)));
        }
    }

    private void requireUnchanged(Optional<Instant> updatedAt, Instant seen) {
        if (!updatedAt.equals(Optional.ofNullable(seen))) {
            throw new EditConflictException();
        }
    }

    @Transactional(readOnly = true)
    public List<BookableOffering> offerings(String tenantId) {
        return offerings.findByTenantIdOrderByTitleAscOfferingIdAsc(tenantId);
    }

    @Transactional(readOnly = true)
    public SlotView slot(String tenantId, String slotId) {
        return slots.findRow(tenantId, slotId)
                .map(row -> SlotView.of(row, Instant.now()))
                .orElseThrow(() -> new ApiProblemException(ApiErrorCode.SLOT_NOT_FOUND, "시간을 찾을 수 없습니다: " + slotId));
    }

    @Transactional(readOnly = true)
    public SlotPage bookableSlots(String tenantId, SlotQuery query) {
        Instant now = Instant.now();
        PageCursor after = query.cursor() != null ? query.cursor() : new PageCursor(query.from(), "");
        List<SlotRow> rows = slots.findBookable(tenantId, now, after.time(), after.id(), query.to(),
                query.offeringId() != null ? query.offeringId() : "", titlePattern(query.title()),
                query.minAvailable(), Limit.of(query.limit() + 1));
        return page(rows, query.limit(), now);
    }

    /**
     * 등록한 시간을 예약할 수 있는지와 관계없이 모두 읽는다.
     *
     * @param offeringId 없으면 모든 예약 상품
     * @param after      첫 페이지면 조회 시작 시각과 빈 문자열
     */
    @Transactional(readOnly = true)
    public SlotPage registeredSlots(String tenantId, String offeringId, PageCursor after, int limit) {
        List<SlotRow> rows = slots.findRegistered(tenantId, after.time(), after.id(),
                offeringId != null ? offeringId : "", Limit.of(limit + 1));
        return page(rows, limit, Instant.now());
    }

    /** @param rows 다음 페이지가 있는지 알 수 있게 하나 더 읽은 결과 */
    private SlotPage page(List<SlotRow> rows, int limit, Instant now) {
        boolean hasNext = rows.size() > limit;
        List<SlotView> items = rows.stream().limit(limit).map(row -> SlotView.of(row, now)).toList();
        SlotView last = hasNext ? items.get(items.size() - 1) : null;
        return new SlotPage(items, last != null ? new PageCursor(last.startsAt(), last.slotId()) : null);
    }

    private SlotRow register(String tenantId, String slotId, BookableOffering offering, SlotDefinition definition) {
        BigDecimal price = BigDecimal.valueOf(definition.unitPrice());
        // 엔진의 상품 ID는 마켓 API에서도 쓰이므로 slotId로 짐작할 수 없게 만든다.
        String productId = "SLOT-" + UUID.randomUUID();
        products.save(Product.builder().id(productId).name(slotId).price(price).category(PRODUCT_CATEGORY).build());
        inventories.save(Inventory.builder().productId(productId)
                .totalQuantity(definition.capacity()).availableQuantity(definition.capacity()).reservedQuantity(0)
                .build());
        BookableSlot slot = BookableSlot.builder()
                .tenantId(tenantId).slotId(slotId).productId(productId).seating(SlotSeating.GENERAL)
                .createdAt(now()).build();
        apply(definition, slot);
        slot = slots.saveAndFlush(slot);
        resources.changeCapacity(stockKey(productId), definition.capacity(), 0, 0);
        return new SlotRow(slot, offering.getTitle(), price, definition.capacity(), definition.capacity());
    }

    private SlotRow replace(BookableSlot slot, BookableOffering offering, SlotDefinition definition) {
        String productId = slot.getProductId();
        Inventory inventory = inventories.findByIdForUpdate(productId)
                .orElseThrow(() -> new IllegalStateException("Inventory not found: " + productId));
        // 선점 중인 수량과 확정된 수량을 더한 값이다. 확정하면 reserved만 줄고 available은 돌아오지 않는다.
        int taken = inventory.getTotalQuantity() - inventory.getAvailableQuantity();
        if (taken > 0) {
            requireSameSale(slot, definition);
        }
        int available = definition.capacity() - taken;
        if (available < 0) {
            throw capacityBelowBookings();
        }
        boolean capacityChanged = inventory.getTotalQuantity() != definition.capacity();
        inventory.setTotalQuantity(definition.capacity());
        inventory.setAvailableQuantity(available);
        inventories.save(inventory);

        BigDecimal price = BigDecimal.valueOf(definition.unitPrice());
        Product product = products.findById(productId)
                .orElseThrow(() -> new IllegalStateException("Product not found: " + productId));
        product.setPrice(price);
        products.save(product);
        apply(definition, slot);
        slots.saveAndFlush(slot);
        changeRedisCapacity(productId, definition.capacity(), taken, inventory.getReservedQuantity(), capacityChanged);
        return new SlotRow(slot, offering.getTitle(), price, definition.capacity(), available);
    }

    private void apply(SlotDefinition definition, BookableSlot slot) {
        slot.setOfferingId(definition.offeringId());
        slot.setStartsAt(definition.startsAt());
        slot.setEndsAt(definition.endsAt());
        slot.setTimeZone(definition.timeZone());
        slot.setSalesStatus(definition.salesStatus());
        slot.setMaxQuantityPerBooking(definition.maxQuantityPerBooking());
        slot.setSalesEndAt(definition.salesEndAt());
        slot.setRefundableUntil(definition.refundableUntil());
        slot.setUpdatedAt(now());
    }

    /** 이미 예약한 사람이 산 것이 달라지는 변경을 막는다. */
    private void requireSameSale(BookableSlot slot, SlotDefinition definition) {
        if (!slot.getOfferingId().equals(definition.offeringId())
                || !slot.getStartsAt().equals(definition.startsAt())
                || !slot.getEndsAt().equals(definition.endsAt())) {
            throw new ApiProblemException(ApiErrorCode.SLOT_HAS_BOOKINGS,
                    "예약이 있는 시간은 예약 상품과 시작·종료 시각을 바꿀 수 없습니다.");
        }
    }

    /**
     * DB 변경을 마친 뒤 커밋하기 전에 Redis 정원을 맞춘다. 실패하면 DB도 되돌리고, 같은 요청을 다시 보내면 이어서
     * 맞춰진다. Redis만 바뀌고 커밋하지 못해도 선점은 DB 잔여 수량을 다시 확인하므로 정원을 넘지 않는다.
     * 정원이 그대로면 사라진 Redis 키를 되살리는 것뿐이라, Redis 장애가 판매 중지를 막지 않게 한다.
     */
    private void changeRedisCapacity(String productId, int capacity, int taken, int reserved, boolean required) {
        try {
            if (!resources.changeCapacity(stockKey(productId), capacity, taken, reserved)) {
                throw capacityBelowBookings();
            }
        } catch (ResourceReservationInfrastructureException failure) {
            if (required) {
                throw failure;
            }
            log.warn("Redis capacity check skipped: productId={}", productId, failure);
        }
    }

    private ApiProblemException capacityBelowBookings() {
        return new ApiProblemException(ApiErrorCode.SLOT_HAS_BOOKINGS, "이미 잡힌 수량보다 정원을 줄일 수 없습니다.");
    }

    private String titlePattern(String title) {
        if (title == null) {
            return "%";
        }
        String escaped = title.toLowerCase(Locale.ROOT)
                .replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return "%" + escaped + "%";
    }

    private String stockKey(String productId) {
        return "inventory:" + productId;
    }

    /** DB가 보관하는 정밀도에 맞춘다. */
    private Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
