package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/**
 * Fields read out of an uploaded commercial invoice PDF, kept per upload.
 *
 * Two jobs: it records the outcome of the upload checklist so the result stays visible
 * on the DL afterwards, and it gives the next invoice for the same party and shipment
 * mode something to compare its consignee/buyer/ports against.
 */
@Entity
@Table(name = "invoice_pdf_data", indexes = {
    @Index(name = "idx_ipd_party_mode", columnList = "party_tally_name,shipment_mode"),
    @Index(name = "idx_ipd_wo",         columnList = "work_order_id")
})
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class InvoicePdfData {

    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "work_order_id", nullable = false)
    private Long workOrderId;

    /** The uploaded PDF this was read from; null if the file was later replaced. */
    @Column(name = "file_storage_id")
    private Long fileStorageId;

    /** Resolved Tally party name — the key for finding this party's previous invoice. */
    @Column(name = "party_tally_name", length = 200)
    private String partyTallyName;

    /** AIR or SEA — ports differ by mode, so comparisons are scoped to it. */
    @Column(name = "shipment_mode", length = 10)
    private String shipmentMode;

    @Column(name = "invoice_number", length = 100)
    private String invoiceNumber;

    @Column(name = "goods_total")  private Double goodsTotal;
    @Column(name = "grand_total")  private Double grandTotal;
    @Column(name = "tax_total")    private Double taxTotal;

    @Column(name = "net_weight")   private Double netWeight;
    @Column(name = "gross_weight") private Double grossWeight;
    @Column(name = "box_size", length = 100)  private String boxSize;
    @Column(name = "box_type", length = 100)  private String boxType;
    @Column(name = "no_of_packs")  private Integer noOfPacks;

    @Column(name = "consignee", length = 600)         private String consignee;
    @Column(name = "buyer", length = 600)             private String buyer;
    @Column(name = "port_of_loading", length = 300)   private String portOfLoading;
    @Column(name = "port_of_discharge", length = 300) private String portOfDischarge;
    @Column(name = "final_destination", length = 300) private String finalDestination;

    /** COMMERCIAL / TAX / UNKNOWN — only COMMERCIAL invoices are checked. */
    @Column(name = "document_type", length = 20)
    private String documentType;

    /** True when every applicable check passed, so the DL can show a tick without re-parsing. */
    @Column(name = "all_passed")
    private boolean allPassed;

    /** Number of checks that failed, for the summary badge. */
    @Column(name = "failed_count")
    private Integer failedCount;

    /** The full checklist as JSON, so the result can be shown exactly as it was at upload. */
    @Column(name = "result_json", length = 4000)
    private String resultJson;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @PrePersist
    void onCreate() { if (createdAt == null) createdAt = LocalDateTime.now(); }
}
