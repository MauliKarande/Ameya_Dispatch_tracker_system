package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * Every invoice mail attempt, sent or failed. Status is a plain string on purpose: an enum column
 * here would get a SQL Server CHECK constraint that ddl-auto never widens.
 */
@Entity
@Table(name = "invoice_mail_log")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class InvoiceMailLog {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "work_order_id", nullable = false)
    private Long workOrderId;

    @Column(length = 50)  private String woNumber;
    @Column(length = 100) private String invoiceNumber;
    @Column(length = 300) private String customerName;
    @Column(length = 500) private String subject;

    /** Where the mail actually went (the test inbox while test mode is on). */
    @Column(length = 1000) private String toEmails;
    @Column(length = 1000) private String ccEmails;

    /** Where it would have gone outside test mode. */
    @Column(length = 1000) private String intendedTo;
    @Column(length = 1000) private String intendedCc;

    @Column(length = 2000) private String attachments;

    /** SENT or FAILED. */
    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "test_mode", nullable = false, columnDefinition = "BIT DEFAULT 0")
    @Builder.Default
    private boolean testMode = false;

    @Column(length = 2000) private String error;
    @Column(length = 100)  private String sentBy;

    @Column(nullable = false)
    private LocalDateTime sentAt;

    /** Message-ID Outlook gave the mail; delivery reports are matched back to it. */
    @Column(length = 500) private String internetMessageId;

    /**
     * What the delivery reports say: PENDING, DELIVERED, DELAYED or BOUNCED. Null for failed and
     * test sends, and for mails sent before delivery tracking existed.
     */
    @Column(length = 20) private String deliveryStatus;

    /** Bounce reasons and which recipients they apply to, for display. */
    @Column(length = 2000) private String deliveryDetail;

    /** Per recipient: address -> {status, detail, at}. */
    @Lob
    @Column(columnDefinition = "NVARCHAR(MAX)")
    private String deliveryJson;

    @Column private LocalDateTime deliveryUpdatedAt;
}
