package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;
import java.time.LocalDateTime;

@Entity
@Table(name = "file_storage")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class FileStorage {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "work_order_id", nullable = false)
    private WorkOrder workOrder;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private FileType fileType;

    @Column(nullable = false)
    private String originalFileName;

    @Column(nullable = false)
    private String storedFileName;

    @Column(nullable = false)
    private String filePath;

    @Column(nullable = false)
    @Builder.Default
    private Integer version = 1;

    @Column(nullable = false, updatable = false)
    private LocalDateTime uploadedAt;

    @Column(length = 100)
    private String uploadedBy;

    @Column(length = 500)
    private String remarks;

    @Column(nullable = false)
    @Builder.Default
    private boolean active = false;

    @Column
    @Builder.Default
    private boolean deleted = false;

    @Column
    private LocalDateTime deletedAt;

    @Column
    private Double amountTotal;

    @Column(nullable = false, columnDefinition = "BIT DEFAULT 0")
    @Builder.Default
    private boolean amountVerified = false;

    // ── PO-wise split invoices ───────────────────────────────────────────
    // A SPLIT file is one purchase order lifted out of the invoice named by parentFileId. The
    // parent stays the uploaded original and is never altered.

    @Column(name = "parent_file_id")
    private Long parentFileId;

    @Column(name = "split_suffix", length = 8)
    private String splitSuffix;

    @Column(name = "split_po_number", length = 60)
    private String splitPoNumber;

    @Column(name = "split_amount")
    private Double splitAmount;

    @Column(name = "split_generated_at")
    private LocalDateTime splitGeneratedAt;

    @PrePersist
    protected void onCreate() { uploadedAt = LocalDateTime.now(); }

    /**
     * SPLIT is deliberately its own type rather than another PDF: the invoice checker and the
     * re-check runner both take "the latest PDF" as the invoice for a DL, and a split must never
     * be mistaken for it.
     */
    public enum FileType { EXCEL, PDF, PACKING, SPLIT }
}
