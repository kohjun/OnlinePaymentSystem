package com.example.payment.domain.repository;

import com.example.payment.domain.model.marketplace.SellerPayoutAccount;
import com.example.payment.domain.model.marketplace.SellerPayoutAccountStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface SellerPayoutAccountRepository extends JpaRepository<SellerPayoutAccount, String> {

    Optional<SellerPayoutAccount> findBySellerId(String sellerId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select account from SellerPayoutAccount account where account.sellerId = :sellerId")
    Optional<SellerPayoutAccount> findBySellerIdForUpdate(@Param("sellerId") String sellerId);

    @Query("select account.sellerId from SellerPayoutAccount account where account.accountNumberCiphertext like 'v1:%'")
    List<String> findSellerIdsWithLegacyAccountNumber();

    boolean existsBySellerIdAndStatus(String sellerId, SellerPayoutAccountStatus status);

    long countByStatus(SellerPayoutAccountStatus status);

    List<SellerPayoutAccount> findByStatusOrderBySubmittedAtAsc(SellerPayoutAccountStatus status, Pageable pageable);
}
