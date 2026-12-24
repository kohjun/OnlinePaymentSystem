package com.example.payment.domain.repository;

import com.example.payment.domain.model.booking.Booking;
import com.example.payment.domain.model.booking.BookingStatus;
import com.example.payment.domain.model.booking.CancellationStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Limit;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface BookingRepository extends JpaRepository<Booking, String> {

    /** 취소가 끝나는 순간에도 예약과 취소의 상태가 어긋나지 않도록 한 번에 읽는다. */
    @EntityGraph(attributePaths = "cancellation")
    Optional<Booking> findByTenantIdAndBookingId(String tenantId, String bookingId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Booking b WHERE b.bookingId = :bookingId")
    Optional<Booking> findForUpdate(@Param("bookingId") String bookingId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Booking b WHERE b.checkoutToken = :checkoutToken")
    Optional<Booking> findByCheckoutTokenForUpdate(@Param("checkoutToken") String checkoutToken);

    /** {@link #findByTenantIdAndBookingId}처럼 취소와 함께 읽는다. */
    @EntityGraph(attributePaths = "cancellation")
    Optional<Booking> findByCheckoutToken(String checkoutToken);

    /** 가장 최근의 취소 요청이 이 상태인 예약 수 */
    long countByTenantIdAndCancellationStatus(String tenantId, CancellationStatus status);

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

    /** 이 키로 잡아 두고 아직 결제하지 않은 예약 수. 기한이 지난 선점은 아직 정리하지 않았어도 세지 않는다. */
    @Query("""
            SELECT COUNT(b) FROM Booking b
            WHERE b.status IN (com.example.payment.domain.model.booking.BookingStatus.HELD,
                               com.example.payment.domain.model.booking.BookingStatus.AWAITING_PAYMENT)
              AND b.expiresAt > :now
              AND b.apiKeyId = :apiKeyId
            """)
    long countUnpaid(@Param("apiKeyId") String apiKeyId, @Param("now") Instant now);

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
     * @param anyStatus       true면 {@code status}를 보지 않는다
     * @param anyCancellation true면 {@code cancellationStatus}를 보지 않는다
     */
    @Query("""
            SELECT b FROM Booking b LEFT JOIN FETCH b.cancellation c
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
              AND (:anyCancellation = TRUE OR c.status = :cancellationStatus)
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
                           @Param("anyCancellation") boolean anyCancellation,
                           @Param("cancellationStatus") CancellationStatus cancellationStatus,
                           @Param("now") Instant now,
                           @Param("beforeCreatedAt") Instant beforeCreatedAt,
                           @Param("beforeBookingId") String beforeBookingId,
                           Limit limit);

    /** 승인했지만 환불 결과를 아직 모르는 예약의 결제. 확인한 지 오래된 순이다. */
    @Query("""
            SELECT p.paymentId FROM BookingCancellation c JOIN PaymentRecord p ON p.reservationId = c.bookingId
            WHERE c.status = com.example.payment.domain.model.booking.CancellationStatus.PROCESSING
            ORDER BY c.checkedAt
            """)
    List<String> findPaymentsBeingRefunded(Limit limit);

    /** 결제사 화면이나 관리자 환불처럼 취소 API 밖에서 모두 환불했는데 예약은 확정된 채인 결제. */
    @Query("""
            SELECT p.paymentId FROM PaymentRecord p JOIN Booking b ON b.bookingId = p.reservationId
            WHERE p.status = 'REFUNDED'
              AND b.status = com.example.payment.domain.model.booking.BookingStatus.CONFIRMED
            ORDER BY p.updatedAt
            """)
    List<String> findRefundedPaymentsOfConfirmedBookings(Limit limit);

    /** 트랜잭션이 끝날 때까지 이름을 잠근다. 다른 트랜잭션이 잠갔으면 풀릴 때까지 기다린다. */
    @Query(value = "SELECT CAST(pg_advisory_xact_lock(hashtextextended(:name, 0)) AS TEXT)", nativeQuery = true)
    String lock(@Param("name") String name);

    /** {@link #lock}과 같지만 기다리지 않는다. 다른 트랜잭션이 잠갔으면 false다. */
    @Query(value = "SELECT pg_try_advisory_xact_lock(hashtextextended(:name, 0))", nativeQuery = true)
    boolean tryLock(@Param("name") String name);
}
