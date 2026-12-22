package com.example.payment.domain.repository;

import com.example.payment.domain.model.marketplace.RaffleCheckoutStatus;
import com.example.payment.domain.model.marketplace.RaffleWinner;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;
import java.time.LocalDateTime;

@Repository
public interface RaffleWinnerRepository extends JpaRepository<RaffleWinner, String> {
    List<RaffleWinner> findBySaleEventIdOrderByCreatedAtAsc(String saleEventId);

    Optional<RaffleWinner> findBySaleEventIdAndCustomerId(String saleEventId, String customerId);

    long countBySaleEventId(String saleEventId);

    long countBySaleEventIdAndCheckoutStatus(String saleEventId, RaffleCheckoutStatus checkoutStatus);

    List<RaffleWinner> findByCheckoutStatusAndCheckoutExpiresAtBefore(
            RaffleCheckoutStatus checkoutStatus, LocalDateTime expiresAt);

    Optional<RaffleWinner> findFirstBySaleEventIdOrderByOfferSequenceDesc(String saleEventId);

    /** 엔티티를 영속성 컨텍스트에 올리지 않고 잠글 이벤트만 찾는다. */
    @Query("select offer.saleEventId from RaffleWinner offer where offer.winnerId = :winnerId")
    Optional<String> findSaleEventId(@Param("winnerId") String winnerId);

    void deleteBySaleEventId(String saleEventId);
}
