package com.example.payment.domain.repository;

import com.example.payment.domain.model.marketplace.SellerPayout;
import com.example.payment.domain.model.marketplace.SellerPayoutStatus;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import jakarta.persistence.LockModeType;

import java.util.List;
import java.util.Optional;

@Repository
public interface SellerPayoutRepository extends JpaRepository<SellerPayout, String> {
    @Query("select p.sourceId from SellerPayout p where p.payoutId = :id and p.sourceType = 'MARKETPLACE_ORDER'")
    Optional<String> findMarketplaceOrderId(@Param("id") String id);

    @Query("select p.sellerId from SellerPayout p where p.payoutId = :id")
    Optional<String> findSellerId(@Param("id") String id);

    List<SellerPayout> findBySellerIdAndStatusOrderByCreatedAtDesc(String sellerId, SellerPayoutStatus status);

    List<SellerPayout> findBySellerIdOrderByCreatedAtDesc(String sellerId);

    Optional<SellerPayout> findByPayoutIdAndSellerId(String payoutId, String sellerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select payout from SellerPayout payout where payout.payoutId = :payoutId")
    Optional<SellerPayout> findByPayoutIdForUpdate(@Param("payoutId") String payoutId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select payout from SellerPayout payout where payout.payoutId = :payoutId and payout.sellerId = :sellerId")
    Optional<SellerPayout> findByPayoutIdAndSellerIdForUpdate(
            @Param("payoutId") String payoutId,
            @Param("sellerId") String sellerId);

    Optional<SellerPayout> findBySourceTypeAndSourceId(String sourceType, String sourceId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from SellerPayout p where p.sourceType = :sourceType and p.sourceId = :sourceId")
    Optional<SellerPayout> findBySourceForUpdate(@Param("sourceType") String sourceType, @Param("sourceId") String sourceId);

    boolean existsBySourceTypeAndSourceId(String sourceType, String sourceId);

    java.util.List<SellerPayout> findByStatusOrderByCreatedAtAsc(SellerPayoutStatus status);

    java.util.List<SellerPayout> findByStatusAndScheduledPayoutDateLessThanEqualOrderByCreatedAtAsc(
            SellerPayoutStatus status,
            java.time.LocalDate scheduledPayoutDate
    );

    java.util.List<SellerPayout> findBySellerIdAndStatusAndReleasedAtBetweenOrderByReleasedAtAsc(
            String sellerId,
            SellerPayoutStatus status,
            java.time.LocalDateTime start,
            java.time.LocalDateTime end
    );

    long countByStatus(SellerPayoutStatus status);

    List<SellerPayout> findByStatusOrderByCreatedAtAsc(SellerPayoutStatus status, Pageable pageable);

    String CURRENT_TRANSFER = """
            select t.transferId from SellerPayoutTransfer t
            where t.payoutId = p.payoutId and t.supersededAt is null
            """;
    String NEVER_SENT = "not exists (" + CURRENT_TRANSFER + ")";
    String CURRENT_TRANSFER_REJECTED = "exists (" + CURRENT_TRANSFER
            + " and t.status = com.example.payment.domain.model.marketplace.PayoutTransferStatus.FAILED)";
    String READY = "p.status = com.example.payment.domain.model.marketplace.SellerPayoutStatus.READY_FOR_RELEASE and ";

    /** 아직 송금을 요청하지 않아 지급을 시작할 수 있는 정산 건. 결과를 기다리는 송금이 있으면 제외한다. */
    @Query("select p from SellerPayout p where " + READY + NEVER_SENT + " order by p.createdAt asc")
    List<SellerPayout> findReleasable(Pageable pageable);

    @Query("select count(p) from SellerPayout p where " + READY + NEVER_SENT)
    long countReleasable();

    /** 송금이 거절되어 운영자가 원인을 확인하고 다시 보내야 하는 정산 건. */
    @Query("select p from SellerPayout p where " + READY + CURRENT_TRANSFER_REJECTED + " order by p.createdAt asc")
    List<SellerPayout> findResendRequired(Pageable pageable);

    @Query("select count(p) from SellerPayout p where " + READY + CURRENT_TRANSFER_REJECTED)
    long countResendRequired();
}
