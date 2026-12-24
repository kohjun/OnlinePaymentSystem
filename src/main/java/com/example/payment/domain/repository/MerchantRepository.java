package com.example.payment.domain.repository;

import com.example.payment.domain.model.merchant.Merchant;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface MerchantRepository extends JpaRepository<Merchant, String> {

    List<Merchant> findAllByOrderByCreatedAtDescTenantIdAsc();

    /**
     * save는 같은 번호가 있으면 덮어쓰므로 등록에 쓰지 않는다.
     *
     * @return 이미 있으면 0
     */
    @Modifying
    @Query(value = """
            INSERT INTO merchants (tenant_id, name, status, created_at, updated_at)
            VALUES (:tenantId, :name, 'ACTIVE', :now, :now)
            ON CONFLICT (tenant_id) DO NOTHING
            """, nativeQuery = true)
    int insertIfAbsent(@Param("tenantId") String tenantId, @Param("name") String name, @Param("now") Instant now);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT m FROM Merchant m WHERE m.tenantId = :tenantId")
    Optional<Merchant> findForUpdate(@Param("tenantId") String tenantId);
}
