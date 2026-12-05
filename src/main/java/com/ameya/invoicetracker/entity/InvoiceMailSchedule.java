package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * A batch of invoice mails the accountant has set to go out at a chosen date and time.
 * Mode and status are plain strings for the same reason as InvoiceMailLog.status.
 */
@Entity
@Table(name = "invoice_mail_schedule")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class InvoiceMailSchedule {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private LocalDateTime runAt;

    /** SELECTED: the DLs picked when scheduling. ALL_READY: whatever is ready and unsent at run time. */
    @Column(nullable = false, length = 20)
    private String mode;

    /** Comma-separated DL ids, for SELECTED. */
    @Lob
    @Column(columnDefinition = "NVARCHAR(MAX)")
    private String workOrderIds;

    /** Invoice-date window, for ALL_READY. */
    @Column private LocalDate fromDate;
    @Column private LocalDate toDate;

    /** SCHEDULED, RUNNING, DONE, CANCELLED or FAILED. */
    @Column(nullable = false, length = 20)
    private String status;

    @Column(length = 500) private String note;
    @Column(length = 50)  private String createdBy;
    @Column(length = 100) private String createdByName;
    @Column(nullable = false) private LocalDateTime createdAt;
    @Column private LocalDateTime startedAt;
    @Column private LocalDateTime finishedAt;

    @Column(length = 1000) private String summary;

    @Lob
    @Column(columnDefinition = "NVARCHAR(MAX)")
    private String resultJson;
}
