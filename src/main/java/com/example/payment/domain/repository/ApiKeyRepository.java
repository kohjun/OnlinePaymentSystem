package com.example.payment.domain.repository;

import com.example.payment.domain.model.api.ApiKey;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface ApiKeyRepository extends JpaRepository<ApiKey, String> {

    Optional<ApiKey> findByKeyHash(String keyHash);

    Optional<ApiKey> findByTenantIdAndApiKeyId(String tenantId, String apiKeyId);

    List<ApiKey> findByTenantIdOrderByCreatedAtDesc(String tenantId);
}
