package com.example.payment.domain.repository;

import com.example.payment.domain.model.booking.BookableSlot;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface BookableSlotRepository extends JpaRepository<BookableSlot, BookableSlot.Key> {

    /** 시간과, 다른 테이블에 있는 이름·가격·정원·잔여 수량. */
    record SlotRow(BookableSlot slot, String title, BigDecimal unitPrice, Integer capacity, Integer availableQuantity) {
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT s FROM BookableSlot s WHERE s.tenantId = :tenantId AND s.slotId = :slotId")
    Optional<BookableSlot> findForUpdate(@Param("tenantId") String tenantId, @Param("slotId") String slotId);

    /** 예약하는 동안 내용이 바뀌지 않게 잠근다. 예약끼리는 서로 기다리지 않고, 사업자의 변경만 기다리게 한다. */
    @Lock(LockModeType.PESSIMISTIC_READ)
    @Query("SELECT s FROM BookableSlot s WHERE s.tenantId = :tenantId AND s.slotId = :slotId")
    Optional<BookableSlot> findForBooking(@Param("tenantId") String tenantId, @Param("slotId") String slotId);

    @Query("""
            SELECT new com.example.payment.domain.repository.BookableSlotRepository$SlotRow(
                s, o.title, p.price, i.totalQuantity, i.availableQuantity)
            FROM BookableSlot s
            JOIN BookableOffering o ON o.tenantId = s.tenantId AND o.offeringId = s.offeringId
            JOIN Product p ON p.id = s.productId
            JOIN Inventory i ON i.productId = s.productId
            WHERE s.tenantId = :tenantId AND s.slotId = :slotId
            """)
    Optional<SlotRow> findRow(@Param("tenantId") String tenantId, @Param("slotId") String slotId);

    /**
     * 지금 예약할 수 있는 시간을 (시작 시각, slotId) 순으로 읽는다. 첫 페이지는 {@code afterStart}에 조회 시작
     * 시각을, {@code afterSlotId}에 빈 문자열을 넣는다.
     *
     * @param offeringId   비어 있으면 모든 예약 상품
     * @param titlePattern 소문자 LIKE 패턴. 전체는 {@code %}
     */
    @Query("""
            SELECT new com.example.payment.domain.repository.BookableSlotRepository$SlotRow(
                s, o.title, p.price, i.totalQuantity, i.availableQuantity)
            FROM BookableSlot s
            JOIN BookableOffering o ON o.tenantId = s.tenantId AND o.offeringId = s.offeringId
            JOIN Product p ON p.id = s.productId
            JOIN Inventory i ON i.productId = s.productId
            WHERE s.tenantId = :tenantId
              AND s.salesStatus = com.example.payment.domain.model.booking.SlotSalesStatus.OPEN
              AND s.salesEndAt > :now
              AND (s.startsAt > :afterStart OR (s.startsAt = :afterStart AND s.slotId > :afterSlotId))
              AND s.startsAt <= :to
              AND (:offeringId = '' OR s.offeringId = :offeringId)
              AND LOWER(o.title) LIKE :titlePattern ESCAPE '!'
              AND i.availableQuantity >= :minAvailable
            ORDER BY s.startsAt, s.slotId
            """)
    List<SlotRow> findBookable(@Param("tenantId") String tenantId,
                               @Param("now") Instant now,
                               @Param("afterStart") Instant afterStart,
                               @Param("afterSlotId") String afterSlotId,
                               @Param("to") Instant to,
                               @Param("offeringId") String offeringId,
                               @Param("titlePattern") String titlePattern,
                               @Param("minAvailable") int minAvailable,
                               Limit limit);

    /** 판매를 멈췄거나 매진됐거나 지난 시간까지 모두 읽는다. 순서와 첫 페이지를 읽는 방법은 {@link #findBookable}과 같다. */
    @Query("""
            SELECT new com.example.payment.domain.repository.BookableSlotRepository$SlotRow(
                s, o.title, p.price, i.totalQuantity, i.availableQuantity)
            FROM BookableSlot s
            JOIN BookableOffering o ON o.tenantId = s.tenantId AND o.offeringId = s.offeringId
            JOIN Product p ON p.id = s.productId
            JOIN Inventory i ON i.productId = s.productId
            WHERE s.tenantId = :tenantId
              AND (s.startsAt > :afterStart OR (s.startsAt = :afterStart AND s.slotId > :afterSlotId))
              AND (:offeringId = '' OR s.offeringId = :offeringId)
            ORDER BY s.startsAt, s.slotId
            """)
    List<SlotRow> findRegistered(@Param("tenantId") String tenantId,
                                 @Param("afterStart") Instant afterStart,
                                 @Param("afterSlotId") String afterSlotId,
                                 @Param("offeringId") String offeringId,
                                 Limit limit);
}
