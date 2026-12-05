package com.ameya.invoicetracker.repository;

import com.ameya.invoicetracker.entity.InvoiceMailSchedule;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.LocalDateTime;
import java.util.List;

public interface InvoiceMailScheduleRepository extends JpaRepository<InvoiceMailSchedule, Long> {
    List<InvoiceMailSchedule> findByStatusAndRunAtLessThanEqualOrderByRunAtAsc(String status, LocalDateTime runAt);
    List<InvoiceMailSchedule> findTop100ByOrderByRunAtDesc();
}
