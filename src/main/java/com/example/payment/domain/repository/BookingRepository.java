package com.example.payment.domain.repository;

import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface BookingRepository extends JpaRepository<Booking, String> {

    Optional<Booking> findByTenantIdAndBookingId(String tenantId, String bookingId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Booking b WHERE b.bookingId = :bookingId")
    Optional<Booking> findForUpdate(@Param("bookingId") String bookingId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Booking b WHERE b.checkoutToken = :checkoutToken")
    Optional<Booking> findByCheckoutTokenForUpdate(@Param("checkoutToken") String checkoutToken);

    Optional<Booking> findByCheckoutToken(String checkoutToken);

    /** 진행 중인 예약. ux_bookings_active_customer와 같은 조건이라 많아야 하나다. */
    @Query("""
            SELECT b FROM Booking b
            WHERE b.tenantId = :tenantId AND b.slotId = :slotId AND b.customerReference = :customerReference
              AND b.status IN (com.example.payment.domain.model.booking.BookingStatus.HELD,
                               com.example.payment.domain.model.booking.BookingStatus.AWAITING_PAYMENT,
                               com.example.payment.domain.model.booking.BookingStatus.PAYMENT_PROCESSING)
            """)
    Optional<Booking> findActive(@Param("tenantId") String tenantId, @Param("slotId") String slotId,
                                 @Param("customerReference") String customerReference);

    @Query("""
            SELECT b.bookingId FROM Booking b
            WHERE b.status IN (com.example.payment.domain.model.booking.BookingStatus.HELD,
                               com.example.payment.domain.model.booking.BookingStatus.AWAITING_PAYMENT)
              AND b.expiresAt <= :now
              AND b.tenantId = :tenantId AND b.slotId = :slotId
            """)
    List<String> findLapsedInSlot(@Param("tenantId") String tenantId, @Param("slotId") String slotId,
                                  @Param("now") Instant now);

    /** 번호순으로 이어 읽는다. 계속 실패하는 예약이 있어도 뒤의 예약이 차례를 얻는다. */
    @Query("""
            SELECT b.bookingId FROM Booking b
            WHERE b.status IN (com.example.payment.domain.model.booking.BookingStatus.HELD,
                               com.example.payment.domain.model.booking.BookingStatus.AWAITING_PAYMENT)
              AND b.expiresAt <= :now
              AND b.bookingId > :afterBookingId
            ORDER BY b.bookingId
            """)
    List<String> findLapsed(@Param("now") Instant now, @Param("afterBookingId") String afterBookingId, Limit limit);

    /**
     * 최근에 만든 순으로 읽는다. 문자열 조건은 비어 있으면 거르지 않는다. 기한이 지난 선점은 만료 작업이 아직
     * 돌지 않았어도 EXPIRED로 찾는다.
     *
     * @param anyStatus true면 {@code status}를 보지 않는다
     */
    @Query("""
            SELECT b FROM Booking b
            WHERE b.tenantId = :tenantId
              AND (:apiKeyId = '' OR b.apiKeyId = :apiKeyId)
              AND (:customerReference = '' OR b.customerReference = :customerReference)
              AND (:slotId = '' OR b.slotId = :slotId)
              AND (:anyStatus = TRUE
                   OR (b.status = :status
                       AND NOT (b.status IN (com.example.payment.domain.model.booking.BookingStatus.HELD,
                                             com.example.payment.domain.model.booking.BookingStatus.AWAITING_PAYMENT)
                                AND b.expiresAt <= :now))
                   OR (:status = com.example.payment.domain.model.booking.BookingStatus.EXPIRED
                       AND b.status IN (com.example.payment.domain.model.booking.BookingStatus.HELD,
                                        com.example.payment.domain.model.booking.BookingStatus.AWAITING_PAYMENT)
                       AND b.expiresAt <= :now))
              AND (b.createdAt < :beforeCreatedAt
                   OR (b.createdAt = :beforeCreatedAt AND b.bookingId < :beforeBookingId))
            ORDER BY b.createdAt DESC, b.bookingId DESC
            """)
    List<Booking> findPage(@Param("tenantId") String tenantId,
                           @Param("apiKeyId") String apiKeyId,
                           @Param("customerReference") String customerReference,
                           @Param("slotId") String slotId,
                           @Param("anyStatus") boolean anyStatus,
                           @Param("status") BookingStatus status,
                           @Param("now") Instant now,
                           @Param("beforeCreatedAt") Instant beforeCreatedAt,
                           @Param("beforeBookingId") String beforeBookingId,
                           Limit limit);

    /** 트랜잭션이 끝날 때까지 이름을 잠근다. 다른 트랜잭션이 잠갔으면 풀릴 때까지 기다린다. */
    @Query(value = "SELECT CAST(pg_advisory_xact_lock(hashtextextended(:name, 0)) AS TEXT)", nativeQuery = true)
    String lock(@Param("name") String name);

    /** {@link #lock}과 같지만 기다리지 않는다. 다른 트랜잭션이 잠갔으면 false다. */
    @Query(value = "SELECT pg_try_advisory_xact_lock(hashtextextended(:name, 0))", nativeQuery = true)
    boolean tryLock(@Param("name") String name);
}
