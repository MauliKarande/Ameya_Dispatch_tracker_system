package com.ameya.invoicetracker.dto;

import lombok.*;

import java.util.ArrayList;
import java.util.List;

/** Outcome of cross-checking an uploaded commercial invoice PDF against its DL. */
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class InvoiceCheckDTO {

    /** One row of the checklist. */
    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Item {
        private String key;        // despAmt, grossWeight, ...
        private String label;      // shown in the UI
        private String expected;   // what the DL (or the party's previous invoice) says
        private String found;      // what the PDF says
        private String status;     // PASS | FAIL | SKIP
        private String note;       // why it was skipped, or how it differs
        private String source;     // DL | PREVIOUS_INVOICE
    }

    /** COMMERCIAL / TAX / UNKNOWN. */
    private String documentType;
    /** False for domestic tax invoices and unreadable files — the checklist does not apply. */
    private boolean applicable;
    /** Why the checklist did not run, when applicable is false. */
    private String note;

    private String invoiceNumberInPdf;
    /** Invoice number of the party's previous invoice used for comparison, when there was one. */
    private String comparedWithInvoice;

    @Builder.Default
    private List<Item> items = new ArrayList<>();

    private int passedCount;
    private int failedCount;
    private int skippedCount;
    private boolean allPassed;
}
