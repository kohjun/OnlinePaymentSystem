package com.example.payment.domain.repository;

import com.example.payment.domain.model.inventory.Inventory;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * 재고 리포지토리
 */
@Repository
public interface InventoryRepository extends JpaRepository<Inventory, String> {

    interface StockCount {
        String getProductId();

        Integer getAvailableQuantity();

        Integer getReservedQuantity();
    }

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT i FROM Inventory i WHERE i.productId = :productId")
    Optional<Inventory> findByIdForUpdate(@Param("productId") String productId);

    /**
     * 낙관적 락을 사용한 재고 업데이트
     */
    @Modifying
    @Query("UPDATE Inventory i SET i.availableQuantity = i.availableQuantity - :quantity, " +
            "i.reservedQuantity = i.reservedQuantity + :quantity, i.version = i.version + 1 " +
            "WHERE i.productId = :productId AND i.availableQuantity >= :quantity AND i.version = :version")
    int reserveInventoryWithVersion(@Param("productId") String productId,
                                    @Param("quantity") int quantity,
                                    @Param("version") Long version);

    /**
     * 예약 확정 (재고 차감)
     */
    @Modifying
    @Query("UPDATE Inventory i SET i.reservedQuantity = i.reservedQuantity - :quantity, " +
            "i.totalQuantity = i.totalQuantity - :quantity, i.version = i.version + 1 " +
            "WHERE i.productId = :productId AND i.reservedQuantity >= :quantity AND i.version = :version")
    int confirmReservationWithVersion(@Param("productId") String productId,
                                      @Param("quantity") int quantity,
                                      @Param("version") Long version);

    /**
     * 예약 취소 (재고 복원)
     */
    @Modifying
    @Query("UPDATE Inventory i SET i.reservedQuantity = i.reservedQuantity - :quantity, " +
            "i.availableQuantity = i.availableQuantity + :quantity, i.version = i.version + 1 " +
            "WHERE i.productId = :productId AND i.reservedQuantity >= :quantity AND i.version = :version")
    int cancelReservationWithVersion(@Param("productId") String productId,
                                     @Param("quantity") int quantity,
                                     @Param("version") Long version);

    /**
     * 진행 중인 예약이 없어 Redis 수량과 비교할 수 있는 재고를 상품 ID 순으로 나눠 읽는다.
     * 예약 이력을 읽지 않고 (product_id, status) 색인으로 진행 중인 예약이 있는지만 확인한다.
     * Inventory를 통째로 읽으면 상품마다 연관된 Product 조회가 따라오므로 수량만 읽는다.
     */
    @Query("SELECT i.productId AS productId, i.availableQuantity AS availableQuantity, " +
            "i.reservedQuantity AS reservedQuantity FROM Inventory i WHERE i.productId > :afterProductId AND NOT EXISTS (" +
            "SELECT 1 FROM InventoryReservationRecord r WHERE r.productId = i.productId AND r.status = 'RESERVED') " +
            "ORDER BY i.productId")
    List<StockCount> findWithoutActiveReservations(@Param("afterProductId") String afterProductId, Pageable pageable);

    /**
     * 가용 재고가 있는 상품 조회
     */
    @Query("SELECT i FROM Inventory i WHERE i.availableQuantity >= :minQuantity")
    List<Inventory> findByAvailableQuantityGreaterThanEqual(@Param("minQuantity") int minQuantity);

    /**
     * 재고 부족 상품 조회
     */
    @Query("SELECT i FROM Inventory i WHERE i.availableQuantity < :threshold")
    List<Inventory> findLowStockProducts(@Param("threshold") int threshold);
}
