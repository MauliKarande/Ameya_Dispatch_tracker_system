package com.ameya.invoicetracker.dto;

import lombok.*;

import java.util.ArrayList;
import java.util.List;

/** What actually changed between two Excel versions of a DL. */
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class RevisionDiffDTO {

    /** A part line, with the same fields the Invoice View shows. */
    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Line {
        private Integer row;
        private String partNo;
        private Integer qty;
        private Double amount;
        private String poNo;
        private String poSrNo;
        private Double ratePc;
        /** For changed lines: what the field was before, as "qty 2 → 5". */
        private String changes;
    }

    private Integer fromVersion;
    private Integer toVersion;

    /** False when a version's file could not be parsed — the lists are then empty. */
    private boolean comparable;
    private String note;

    @Builder.Default private List<Line> added   = new ArrayList<>();
    @Builder.Default private List<Line> removed = new ArrayList<>();
    @Builder.Default private List<Line> changed = new ArrayList<>();

    private int addedCount;
    private int removedCount;
    private int changedCount;

    /** True when the revision only took parts away, which leaves Stock untouched. */
    private boolean removalsOnly;
}
