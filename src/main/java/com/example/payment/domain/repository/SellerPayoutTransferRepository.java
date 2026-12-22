package com.example.payment.domain.repository;

import com.example.payment.domain.model.marketplace.SellerPayoutTransfer;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface SellerPayoutTransferRepository extends JpaRepository<SellerPayoutTransfer, String> {
    @org.springframework.data.jpa.repository.Query("select t.payoutId from SellerPayoutTransfer t where t.transferId = :id")
    Optional<String> findPayoutId(@org.springframework.data.repository.query.Param("id") String id);
    Optional<SellerPayoutTransfer> findByPayoutIdAndIdempotencyKey(String payoutId, String idempotencyKey);

    Optional<SellerPayoutTransfer> findByIdempotencyKey(String idempotencyKey);

    Optional<SellerPayoutTransfer> findByProviderTransferId(String providerTransferId);

    Optional<SellerPayoutTransfer> findByPayoutId(String payoutId);

    List<SellerPayoutTransfer> findByPayoutIdIn(Collection<String> payoutIds);

    List<SellerPayoutTransfer> findByStatusInAndUpdatedAtBeforeOrderByUpdatedAtAsc(
            Collection<com.example.payment.domain.model.marketplace.PayoutTransferStatus> statuses,
            LocalDateTime updatedBefore,
            Pageable pageable);
}
