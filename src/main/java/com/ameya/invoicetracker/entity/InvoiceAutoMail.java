package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * What the automatic invoice mail did for a DL when its collection was marked done: WAITING (and
 * why), FAILED (and why), MONTHLY (goes with the month's batch) or SENDING. Kept apart from
 * WorkOrder so this background job never overwrites a DL someone is editing at the same moment.
 * Once a mail is actually sent the mail log is what counts, not this row.
 */
@Entity
@Table(name = "invoice_auto_mail")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class InvoiceAutoMail {
    @Id
    @Column(name = "work_order_id")
    private Long workOrderId;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(length = 1000)
    private String note;

    @Column(nullable = false)
    private LocalDateTime updatedAt;
}
