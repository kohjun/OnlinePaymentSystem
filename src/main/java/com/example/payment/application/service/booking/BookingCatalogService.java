package com.example.payment.application.service.booking;

import com.example.payment.domain.model.booking.BookableOffering;
import com.example.payment.domain.model.booking.BookableSlot;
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

    /** @param created 새로 등록했으면 true, 기존 내용을 바꿨으면 false */
    public record Registration<T>(T value, boolean created) {
    }

    /** @param next 다음 페이지가 없으면 null */
    public record SlotPage(List<SlotView> items, SlotCursor next) {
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

    @Transactional(readOnly = true)
    public SlotView slot(String tenantId, String slotId) {
        return slots.findRow(tenantId, slotId)
                .map(row -> SlotView.of(row, Instant.now()))
                .orElseThrow(() -> new ApiProblemException(ApiErrorCode.SLOT_NOT_FOUND, "시간을 찾을 수 없습니다: " + slotId));
    }

    @Transactional(readOnly = true)
    public SlotPage bookableSlots(String tenantId, SlotQuery query) {
        Instant now = Instant.now();
        SlotCursor after = query.cursor() != null ? query.cursor() : new SlotCursor(query.from(), "");
        List<SlotRow> rows = slots.findBookable(tenantId, now, after.startsAt(), after.slotId(), query.to(),
                query.offeringId() != null ? query.offeringId() : "", titlePattern(query.title()),
                query.minAvailable(), Limit.of(query.limit() + 1));
        boolean hasNext = rows.size() > query.limit();
        List<SlotView> items = rows.stream().limit(query.limit()).map(row -> SlotView.of(row, now)).toList();
        SlotView last = hasNext ? items.get(items.size() - 1) : null;
        return new SlotPage(items, last != null ? new SlotCursor(last.startsAt(), last.slotId()) : null);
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
        return new SlotRow(slot, offering.getTitle(), price, definition.capacity());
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
        return new SlotRow(slot, offering.getTitle(), price, available);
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
