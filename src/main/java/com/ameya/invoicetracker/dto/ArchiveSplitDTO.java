package com.ameya.invoicetracker.dto;

import lombok.*;

import java.util.List;

/**
 * What the Split Archive page shows for one month of the export invoice folder, and what comes back
 * after the selected invoices have been written.
 */
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class ArchiveSplitDTO {

    private String year;
    private String month;
    private String root;

    /** False when the service account can read the share but not write to it. */
    private boolean canWriteToArchive;
    /** Where files actually went when the share is read-only — otherwise null. */
    private String stagingDir;
    private String note;

    private List<Invoice> invoices;

    /** One invoice folder in the month. */
    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Invoice {
        /** The folder name, which is how the archive identifies an invoice. */
        private String folder;
        private String invoiceNumber;
        private String party;
        private String currency;
        private int poCount;
        private int itemCount;
        private Double total;
        private List<String> poNumbers;

        /** How many split files the folder already holds. */
        private int existingSplits;
        /** True when there is more than one purchase order and nothing has been written yet. */
        private boolean needsSplit;
        /** Why this one cannot be split, when it cannot. */
        private String problem;

        /** Filled in by a generate run. */
        private String outcome;
        private int written;
    }
}
