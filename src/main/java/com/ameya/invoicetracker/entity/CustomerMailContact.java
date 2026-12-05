package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * Who a customer's invoices are emailed to. Keyed by the customer name exactly as the DL carries it,
 * so two DL customers that share one Tally ledger (the Flowserve Brasil sites) keep their own
 * addresses.
 */
@Entity
@Table(name = "customer_mail_contacts")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class CustomerMailContact {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "customer_name", unique = true, nullable = false, length = 300)
    private String customerName;

    /** Comma- or semicolon-separated addresses. */
    @Column(name = "to_emails", length = 1000)
    private String toEmails;

    @Column(name = "cc_emails", length = 1000)
    private String ccEmails;

    /** Send the PO-wise split invoices instead of the plain invoice (all Sulzer, Trillium USA). */
    @Column(name = "send_split", nullable = false, columnDefinition = "BIT DEFAULT 0")
    @Builder.Default
    private boolean sendSplit = false;

    /** One mail per split invoice instead of all splits in one mail. */
    @Column(name = "mail_per_split", nullable = false, columnDefinition = "BIT DEFAULT 0")
    @Builder.Default
    private boolean mailPerSplit = false;

    @Column(length = 500)
    private String notes;

    /** Person in Accounts who mails this customer's invoices by hand; the tracker then never mails them. */
    @Column(length = 100)
    private String manualSender;

    @Column private LocalDateTime updatedAt;
    @Column(length = 100) private String updatedBy;
}
