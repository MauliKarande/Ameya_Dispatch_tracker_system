package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * Every change to a customer's mail addresses, old and new side by side, so an address typed over
 * by mistake can always be found again.
 */
@Entity
@Table(name = "customer_mail_contact_history")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class CustomerMailContactHistory {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "customer_name", nullable = false, length = 300)
    private String customerName;

    @Column(length = 1000) private String oldTo;
    @Column(length = 1000) private String newTo;
    @Column(length = 1000) private String oldCc;
    @Column(length = 1000) private String newCc;

    /** Split / per-split / notes changes, in words. */
    @Column(length = 1000) private String otherChanges;

    @Column(length = 100) private String changedBy;
    @Column(nullable = false) private LocalDateTime changedAt;
}
