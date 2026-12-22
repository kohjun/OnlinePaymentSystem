package com.example.payment.domain.repository;

import com.example.payment.domain.model.marketplace.SettlementStatement;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

@Repository
public interface SettlementStatementRepository extends JpaRepository<SettlementStatement, String> {
    List<SettlementStatement> findBySellerIdOrderByPeriodEndDescCreatedAtDesc(String sellerId);

    Optional<SettlementStatement> findBySellerIdAndPeriodStartAndPeriodEnd(
            String sellerId,
            LocalDate periodStart,
            LocalDate periodEnd
    );
}
