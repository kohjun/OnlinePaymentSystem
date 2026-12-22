package com.example.payment.domain.repository;

import com.example.payment.domain.entity.InventorySyncIssue;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface InventorySyncIssueRepository extends JpaRepository<InventorySyncIssue, String> {

    List<InventorySyncIssue> findByStatusOrderByCreatedAtAsc(String status, Pageable pageable);

    List<InventorySyncIssue> findByStatusAndIssueTypeInOrderByUpdatedAtAsc(
            String status, Collection<String> issueTypes, Pageable pageable);

    List<InventorySyncIssue> findByStatusAndIssueTypeNotInOrderByUpdatedAtAsc(
            String status, Collection<String> issueTypes, Pageable pageable);

    long countByStatus(String status);
}
