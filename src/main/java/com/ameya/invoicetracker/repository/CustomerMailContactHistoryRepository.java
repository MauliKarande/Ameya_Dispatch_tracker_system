package com.ameya.invoicetracker.repository;

import com.ameya.invoicetracker.entity.CustomerMailContactHistory;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CustomerMailContactHistoryRepository extends JpaRepository<CustomerMailContactHistory, Long> {
    List<CustomerMailContactHistory> findByCustomerNameIgnoreCaseOrderByChangedAtDesc(String customerName);
}
