package com.ameya.invoicetracker.repository;

import com.ameya.invoicetracker.entity.CustomerMailContact;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

public interface CustomerMailContactRepository extends JpaRepository<CustomerMailContact, Long> {
    Optional<CustomerMailContact> findByCustomerNameIgnoreCase(String customerName);
    List<CustomerMailContact> findAllByOrderByCustomerNameAsc();
}
