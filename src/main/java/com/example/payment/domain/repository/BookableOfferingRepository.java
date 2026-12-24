package com.example.payment.domain.repository;

import com.example.payment.domain.model.booking.BookableOffering;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface BookableOfferingRepository extends JpaRepository<BookableOffering, BookableOffering.Key> {

    Optional<BookableOffering> findByTenantIdAndOfferingId(String tenantId, String offeringId);

    List<BookableOffering> findByTenantIdOrderByTitleAscOfferingIdAsc(String tenantId);

    /**
     * 같은 식별자로 처음 등록하는 요청이 겹치면 차례로 처리한다. 아직 행이 없어 행 잠금으로는 막을 수 없다.
     * 잠금은 트랜잭션이 끝나면 풀린다. void 결과는 읽을 수 없어 문자열로 바꾼다.
     */
    @Query(value = "SELECT CAST(pg_advisory_xact_lock(hashtextextended(:name, 0)) AS TEXT)", nativeQuery = true)
    String lockRegistration(@Param("name") String name);
}
