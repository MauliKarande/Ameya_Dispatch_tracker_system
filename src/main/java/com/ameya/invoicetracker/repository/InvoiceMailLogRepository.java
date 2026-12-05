package com.ameya.invoicetracker.repository;

import com.ameya.invoicetracker.entity.InvoiceMailLog;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface InvoiceMailLogRepository extends JpaRepository<InvoiceMailLog, Long> {
    List<InvoiceMailLog> findByWorkOrderIdOrderBySentAtDesc(Long workOrderId);

    @Query("SELECT l FROM InvoiceMailLog l WHERE l.workOrderId IN :ids ORDER BY l.sentAt DESC")
    List<InvoiceMailLog> findForWorkOrders(@Param("ids") Collection<Long> ids);

    List<InvoiceMailLog> findTop200ByOrderBySentAtDesc();

    /** Real mails recent enough that a delivery report could still arrive for them. */
    @Query("SELECT l FROM InvoiceMailLog l WHERE l.status = 'SENT' AND l.testMode = false "
            + "AND l.deliveryStatus IS NOT NULL AND l.sentAt >= :since ORDER BY l.sentAt DESC")
    List<InvoiceMailLog> findTrackedSince(@Param("since") LocalDateTime since);
}
