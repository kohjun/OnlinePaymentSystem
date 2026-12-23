package com.example.payment.domain.repository;

import com.example.payment.domain.entity.TossPaymentIntent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface TossPaymentIntentRepository extends JpaRepository<TossPaymentIntent, String> {
    // 발급된 가상계좌는 기한이 지나도 토스에 취소를 확인할 때까지 입금될 수 있다. 진행 중 결제를 셀 때는 기한과 관계없이 포함한다.

    @Query("select i.inventoryReservationId from TossPaymentIntent i where i.intentId = :id")
    Optional<String> findHoldId(@Param("id") String id);
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from TossPaymentIntent i where i.intentId = :id")
    Optional<TossPaymentIntent> findByIdForUpdate(@Param("id") String id);
    Optional<TossPaymentIntent> findByIdempotencyKey(String idempotencyKey);

    Optional<TossPaymentIntent> findByOrderId(String orderId);

    Optional<TossPaymentIntent> findByPaymentKey(String paymentKey);

    Optional<TossPaymentIntent> findByWorkflowId(String workflowId);

    @Query("""
            SELECT COUNT(t) > 0
            FROM TossPaymentIntent t
            WHERE t.saleEventId = :saleEventId
              AND t.seatId = :seatId
              AND t.customerId = :customerId
              AND t.status IN :statuses
              AND (t.expiresAt > :now OR t.status = 'WAITING_FOR_DEPOSIT')
            """)
    boolean existsActiveSeatCheckout(
            @Param("saleEventId") String saleEventId,
            @Param("seatId") String seatId,
            @Param("customerId") String customerId,
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now
    );

    /** 워크플로가 입금을 기다리는 중인 결제는 뺀다. 웹훅과 워크플로의 타이머가 처리하므로 매번 조회할 필요가 없다. */
    @Query("""
            SELECT t FROM TossPaymentIntent t
            WHERE t.status IN :statuses
              AND (
                t.updatedAt < :cutoff
                OR (t.updatedAt IS NULL AND t.createdAt < :cutoff)
              )
              AND NOT (
                t.status = 'WAITING_FOR_DEPOSIT'
                AND t.workflowId IS NOT NULL
                AND EXISTS (
                    SELECT 1 FROM PaymentRecord p
                    WHERE p.orderId = t.orderId
                      AND p.status = 'WAITING_FOR_DEPOSIT'
                      AND p.depositReversedAt IS NULL
                )
              )
            """)
    List<TossPaymentIntent> findRecoverableIntents(
            @Param("statuses") Collection<String> statuses,
            @Param("cutoff") LocalDateTime cutoff
    );

    @Query("""
            SELECT COALESCE(SUM(t.quantity), 0)
            FROM TossPaymentIntent t
            WHERE t.saleEventId = :saleEventId
              AND t.marketplaceCheckoutType = :checkoutType
              AND t.status IN :statuses
              AND (t.expiresAt > :now OR t.status = 'WAITING_FOR_DEPOSIT')
            """)
    long sumActiveMarketplaceQuantity(
            @Param("saleEventId") String saleEventId,
            @Param("checkoutType") String checkoutType,
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now
    );

    @Query("""
            SELECT COUNT(t)
            FROM TossPaymentIntent t
            WHERE t.marketplaceSourceId = :sourceId
              AND t.status IN :statuses
              AND (t.expiresAt > :now OR t.status = 'WAITING_FOR_DEPOSIT')
            """)
    long countActiveMarketplaceSource(
            @Param("sourceId") String sourceId,
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now
    );

    @Query("""
            SELECT COALESCE(SUM(t.quantity), 0)
            FROM TossPaymentIntent t
            WHERE t.saleEventId = :saleEventId
              AND t.customerId = :customerId
              AND t.status IN :statuses
              AND (t.expiresAt > :now OR t.status = 'WAITING_FOR_DEPOSIT')
            """)
    long sumActiveMarketplaceQuantityForCustomer(
            @Param("saleEventId") String saleEventId,
            @Param("customerId") String customerId,
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now
    );

    @Query("""
            SELECT COUNT(t)
            FROM TossPaymentIntent t
            WHERE t.saleEventId = :saleEventId
              AND t.customerId = :customerId
              AND t.status IN :statuses
              AND (t.expiresAt > :now OR t.status = 'WAITING_FOR_DEPOSIT')
            """)
    long countActiveCheckoutsForCustomer(
            @Param("saleEventId") String saleEventId,
            @Param("customerId") String customerId,
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now
    );

    @Query("""
            SELECT COUNT(t)
            FROM TossPaymentIntent t
            WHERE t.saleEventId = :saleEventId
              AND t.status IN :statuses
              AND (t.expiresAt > :now OR t.status = 'WAITING_FOR_DEPOSIT')
            """)
    long countActiveCheckouts(
            @Param("saleEventId") String saleEventId,
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now
    );

    List<TossPaymentIntent> findByStatusAndExpiresAtBefore(String status, LocalDateTime expiresAt);
}
