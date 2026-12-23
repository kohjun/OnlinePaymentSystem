package com.example.payment.domain.repository;

import com.example.payment.domain.model.marketplace.PayoutTransferStatus;
import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SellerPayoutTransferRepository extends JpaRepository<SellerPayoutTransfer, String> {
    @Query("select t.payoutId from SellerPayoutTransfer t where t.transferId = :id")
    Optional<String> findPayoutId(@Param("id") String id);

    Optional<SellerPayoutTransfer> findByIdempotencyKey(String idempotencyKey);

    Optional<SellerPayoutTransfer> findByProviderTransferId(String providerTransferId);

    /** 정산 건의 현재 송금. 재송금으로 대체된 이전 송금은 제외한다. */
    @Query(
            "select t from SellerPayoutTransfer t where t.payoutId = :payoutId and t.supersededAt is null")
    Optional<SellerPayoutTransfer> findCurrentByPayoutId(
            @Param("payoutId") String payoutId);

    @Query(
            "select t from SellerPayoutTransfer t where t.payoutId in :payoutIds and t.supersededAt is null")
    List<SellerPayoutTransfer> findCurrentByPayoutIdIn(
            @Param("payoutIds") Collection<String> payoutIds);

    boolean existsByPayoutIdAndStatusNot(String payoutId, PayoutTransferStatus status);

    /** 새 송금으로 대체한 이전 송금 가운데 이 상태인 것이 있는지. */
    boolean existsByPayoutIdAndStatusAndSupersededAtIsNotNull(String payoutId, PayoutTransferStatus status);

    /** 셀러에게 나갔거나 나갈 수 있는 금액. 결과를 모르는 송금은 날짜와 관계없이 나간 것으로 본다. */
    @Query("""
            select coalesce(sum(t.amount), 0) from SellerPayoutTransfer t, SellerPayout p
            where p.payoutId = t.payoutId and p.sellerId = :sellerId
              and (t.status in (com.example.payment.domain.model.marketplace.PayoutTransferStatus.CREATED,
                                com.example.payment.domain.model.marketplace.PayoutTransferStatus.PROCESSING,
                                com.example.payment.domain.model.marketplace.PayoutTransferStatus.UNKNOWN)
                or (t.status = com.example.payment.domain.model.marketplace.PayoutTransferStatus.SUCCEEDED
                    and (t.payoutDate >= :since or t.completedAt >= :sinceTime)))
            """)
    BigDecimal sumCommittedToSeller(
            @Param("sellerId") String sellerId,
            @Param("since") LocalDate since,
            @Param("sinceTime") LocalDateTime sinceTime);

    long countByStatus(PayoutTransferStatus status);

    List<SellerPayoutTransfer> findByStatusOrderByCreatedAtAsc(PayoutTransferStatus status, Pageable pageable);

    List<SellerPayoutTransfer> findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            Collection<PayoutTransferStatus> statuses,
            LocalDateTime updatedBefore,
            Pageable pageable);
}
