package com.ameya.invoicetracker.repository;

import com.ameya.invoicetracker.entity.InvoiceAutoMail;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;

public interface InvoiceAutoMailRepository extends JpaRepository<InvoiceAutoMail, Long> {
    List<InvoiceAutoMail> findByStatusIn(Collection<String> statuses);
}
