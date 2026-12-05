package com.ameya.invoicetracker.dto;

import lombok.*;

import java.util.List;

/**
 * What the Split Invoice button shows before anything is written, and what it reports afterwards.
 *
 * The preview exists so a wrong split is caught by eye before ten files are created: it names every
 * purchase order found, what each one will be worth, and whether the parts add back up to the
 * invoice. When {@code canGenerate} is false the problems list says why, and nothing may be written.
 */
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class InvoiceSplitDTO {

    private Long sourceFileId;
    private String sourceFileName;
    private String invoiceNumber;
    private String currency;

    /** Commercial-invoice pages read, out of however many the uploaded file holds. */
    private int commercialPages;
    private int totalPagesInFile;

    private int itemCount;
    private Double invoiceTotal;
    private String invoiceQty;

    /** Sum of the per-PO totals, and how far that is from the invoice — must be zero to generate. */
    private Double splitTotal;
    private Double difference;

    private boolean canGenerate;
    private boolean alreadyExists;
    private List<String> problems;

    private List<Part> parts;

    /** One generated invoice: a suffix, its purchase order and what it comes to. */
    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Part {
        private String suffix;
        private String poNumber;
        private String poDate;
        private int itemCount;
        private String qty;
        private Double amount;
        private String fileName;
        /** Set only once the file exists, so the list can link straight to it. */
        private Long fileId;
        private String downloadUrl;
    }
}
