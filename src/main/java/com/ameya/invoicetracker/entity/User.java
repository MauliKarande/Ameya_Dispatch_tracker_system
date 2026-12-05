package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "users")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(unique = true, nullable = false, length = 50)
    private String username;

    @Column(nullable = false)
    private String password;

    @Column(nullable = false, length = 100)
    private String fullName;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    private Role role;

    @Column(nullable = false)
    @Builder.Default
    private boolean active = true;

    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    protected void onCreate() {
        createdAt = LocalDateTime.now();
    }

    public enum Role {
        ADMIN,             // User management — cannot touch dispatches
        GENERAL_MANAGER,   // Creates/edits dispatches
        STORE,             // Stock, Packing, Ready For Dispatch, Collection
        INVOICE_CREATOR,   // Invoice work
        SALES_EXECUTIVE,   // Marks Ready For Dispatch as done
        GUEST,             // View only
        LOGISTIC,          // View only (like GUEST) + Export Dispatch Data
        ACCOUNTANT         // View only + emails finished invoices to customers
    }
}
