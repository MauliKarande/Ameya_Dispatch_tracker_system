package com.ameya.invoicetracker.service;

import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pulls the fields needed to cross-check an uploaded invoice PDF against its DL.
 *
 * Both invoice templates in use (export COMMERCIAL INVOICE and domestic GST TAX INVOICE)
 * lose their column layout in text extraction — numbers glue to labels, and some labels
 * come out letter-spaced ("N e t Weight"). Matching is therefore done against a
 * whitespace-collapsed and, where needed, whitespace-stripped form of each line.
 */
@Service
@Slf4j
public class InvoicePdfExtractService {

    /** Amounts always carry exactly two decimals; quantities never do. */
    private static final Pattern AMOUNT = Pattern.compile("(\\d[\\d,]*\\.\\d{2})(?!\\d)");
    /** "INVOICE NO: 26224" / "INVOICE NO: S/26-27/00022" — printed in both templates' footer. */
    private static final Pattern INV_NO_FOOTER = Pattern.compile("INVOICE\\s*NO\\s*[:.]\\s*([A-Z0-9/\\-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern INV_NO_HEADER = Pattern.compile("Invoice\\s*No\\.?\\s*[:.]?\\s*([A-Z0-9/\\-]+)", Pattern.CASE_INSENSITIVE);
    /** Weights survive as "grossweight:30.00" / "netweight:20.00" once spaces are stripped. */
    private static final Pattern GROSS_WT = Pattern.compile("gross\\s*weight\\s*[:.]?\\s*([\\d][\\d.,]*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern NET_WT   = Pattern.compile("net\\s*weight\\s*[:.]?\\s*([\\d][\\d.,]*)", Pattern.CASE_INSENSITIVE);
    /** "1 WOODEN BOX", "02 CORRUGATED BOX" — the packs count and its box type. */
    /**
     * The packs column reads "01 CORRUGATED BOX", but the neighbouring weights column is
     * interleaved into the same extracted line ("01 CORRUGATED  Gross Weight : 20.00 kgs."),
     * so only the count and the material are matched — the word BOX may be far away or on
     * the next line.
     */
    private static final Pattern PACKS    = Pattern.compile(
            "(\\d{1,3})\\s+(WOODEN|CORRUGATED|COURAGATED|PLYWOOD|CARTON|FIBRE|FIBER|CARDBOARD"
          + "|PALLET|CASE|CRATE|DRUM|BUNDLE)\\b",
            Pattern.CASE_INSENSITIVE);
    /**
     * The value line under "PORT OF DISCHARGE" also carries the bank/branch column that sits
     * to its right in the printed layout; everything from these markers on is that column.
     */
    private static final Pattern PORT_NOISE = Pattern.compile(
            "\\s*(?:SHIRWAL\\s+BRANCH|PUNE\\s+SATARA\\s+HIGHWAY|INDIA\\s+SWIFT\\s+CODE|SWIFT\\s+CODE"
          + "|NAME\\s*-\\s*HDFC|REF\\.?\\s*CC\\s*ACCOUNT|BANKERS|A/C\\s*NO).*$",
            Pattern.CASE_INSENSITIVE);
    /**
     * "P.O.No. 4502502792    8-Aug-26" — the PO the line belongs to. Deliberately does not
     * match "PO.SR.No.", which is the PO serial rather than the PO number.
     */
    private static final Pattern PO_NO = Pattern.compile(
            "P\\s*\\.?\\s*O\\s*\\.?\\s*No\\s*\\.?\\s*:?\\s*([A-Za-z0-9][A-Za-z0-9\\-/]{2,})",
            Pattern.CASE_INSENSITIVE);
    /** Dimensions such as 14'' X 14'' X 8''  or  23"X21"X23" */
    private static final Pattern BOX_DIMS = Pattern.compile("(\\d+\\s*(?:''|\"|”|’’)?\\s*[xX]\\s*\\d+\\s*(?:''|\"|”|’’)?\\s*[xX]\\s*\\d+\\s*(?:''|\"|”|’’)?)");

    @Getter @Setter
    public static class Fields {
        // amounts
        private Double goodsTotal;      // pre-tax goods total — what DESP. AMT. represents
        private Double grandTotal;      // including tax, when the invoice shows one
        private Double taxTotal;
        // identity
        private String invoiceNumber;
        // packing
        private Double netWeight;
        private Double grossWeight;
        private String boxSize;
        private Integer noOfPacks;
        private String boxType;
        // shipping / parties — compared against the party's previous invoice
        private String consignee;
        private String buyer;
        private String portOfLoading;
        private String portOfDischarge;
        private String finalDestination;
        /** Every distinct PO number printed on the invoice. */
        private List<String> poNumbers = new ArrayList<>();

        /** COMMERCIAL (export) or TAX (domestic GST) — only commercial invoices are checked. */
        private String documentType;

        private String note;            // why extraction produced nothing

        public boolean isCommercial() { return "COMMERCIAL".equals(documentType); }

        public boolean anyFound() {
            return goodsTotal != null || grandTotal != null || invoiceNumber != null
                || netWeight != null || grossWeight != null || noOfPacks != null;
        }
        /** The figure to compare against the DL: pre-tax when known, else the invoice total. */
        public Double comparableTotal() { return goodsTotal != null ? goodsTotal : grandTotal; }
    }

    public Fields extract(byte[] pdfBytes) {
        Fields f = new Fields();
        if (pdfBytes == null || pdfBytes.length == 0) { f.setNote("Empty file"); return f; }

        String text;
        try (PDDocument doc = PDDocument.load(new ByteArrayInputStream(pdfBytes))) {
            if (doc.isEncrypted()) { f.setNote("PDF is password protected"); return f; }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            text = stripper.getText(doc);
        } catch (Exception e) {
            log.warn("Could not read invoice PDF: {}", e.getMessage());
            f.setNote("Could not read this PDF");
            return f;
        }

        if (text == null || text.isBlank()) {
            f.setNote("No text found — this looks like a scanned image rather than a digital invoice");
            return f;
        }

        List<String> lines = text.lines().map(String::trim).filter(s -> !s.isEmpty()).toList();
        f.setDocumentType(detectDocumentType(lines));
        extractTotals(lines, f);
        extractInvoiceNumber(lines, f);
        extractPacking(lines, f);
        extractShipping(lines, f);
        extractPoNumbers(lines, f);

        if (!f.anyFound() && f.getNote() == null) f.setNote("No recognisable invoice fields found");
        return f;
    }

    /**
     * Export invoices are headed "COMMERCIAL INVOICE"; domestic ones "Tax Invoice" with the
     * CGST/SGST declaration. Only the former carry the shipping fields this check relies on.
     */
    private String detectDocumentType(List<String> lines) {
        int limit = Math.min(lines.size(), 40);
        for (int i = 0; i < limit; i++) {
            String up = lines.get(i).toUpperCase();
            if (up.contains("COMMERCIAL INVOICE")) return "COMMERCIAL";
            if (up.contains("TAX INVOICE"))        return "TAX";
        }
        // Export layouts always name a port; fall back on that when the heading is missing
        for (String l : lines) {
            String up = l.toUpperCase();
            if (up.contains("PORT OF DISCHARGE") || up.contains("PORT OF LOADING")) return "COMMERCIAL";
        }
        return "UNKNOWN";
    }

    // ── amounts ──────────────────────────────────────────────────────────
    private void extractTotals(List<String> lines, Fields f) {
        double taxTotal = 0; boolean sawTax = false;
        for (String line : lines) {
            String low = line.toLowerCase();
            boolean isGrand = low.contains("grand total");
            boolean isTax   = low.contains("sgst") || low.contains("cgst") || low.contains("igst");
            boolean isTotal = low.contains("total");
            if (!isGrand && !isTax && !isTotal) continue;
            if (low.contains("in words")) continue;      // "TOTAL AMOUNT CHARGABLE (IN WORDS)"

            Double amount = largestAmountOn(line);
            if (amount == null) continue;
            if (isGrand)      f.setGrandTotal(amount);   // last wins — totals sit at the end
            else if (isTax) { taxTotal += amount; sawTax = true; }
            else              f.setGoodsTotal(amount);
        }
        if (sawTax) f.setTaxTotal(round(taxTotal));
    }

    // ── invoice number ───────────────────────────────────────────────────
    private void extractInvoiceNumber(List<String> lines, Fields f) {
        // The footer form is the most reliable: it repeats on every page and is unambiguous.
        for (int i = lines.size() - 1; i >= 0; i--) {
            Matcher m = INV_NO_FOOTER.matcher(lines.get(i));
            if (m.find() && !m.group(1).isBlank()) { f.setInvoiceNumber(m.group(1).trim()); return; }
        }
        for (String line : lines) {
            if (line.toLowerCase().contains("gstin")) continue;   // "GSTIN Invoice No:" is a different field
            Matcher m = INV_NO_HEADER.matcher(line);
            if (m.find() && !m.group(1).isBlank()) { f.setInvoiceNumber(m.group(1).trim()); return; }
        }
    }

    // ── weights, box size, packs ─────────────────────────────────────────
    private void extractPacking(List<String> lines, Fields f) {
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            // Labels can be letter-spaced ("N e t  Weight"), so match on a space-free copy
            String squashed = line.replaceAll("\\s+", "");

            if (f.getGrossWeight() == null) {
                Matcher m = GROSS_WT.matcher(squashed);
                if (m.find()) f.setGrossWeight(parseNum(m.group(1)));
            }
            if (f.getNetWeight() == null) {
                Matcher m = NET_WT.matcher(squashed);
                if (m.find()) f.setNetWeight(parseNum(m.group(1)));
            }
            if (f.getNoOfPacks() == null) {
                Matcher m = PACKS.matcher(line);
                if (m.find()) {
                    try { f.setNoOfPacks(Integer.parseInt(m.group(1))); } catch (NumberFormatException ignored) { }
                    String material = m.group(2).toUpperCase();
                    boolean container = material.matches("PALLET|CASE|CRATE|DRUM|BUNDLE");
                    f.setBoxType(container ? material : material + " BOX");
                }
            }
            if (f.getBoxSize() == null && line.toUpperCase().replaceAll("\\s+", "").contains("BOXSIZE")) {
                // The dimensions sit either on this line or on one of the next two
                Matcher m = BOX_DIMS.matcher(line);
                if (m.find()) { f.setBoxSize(tidyDims(m.group(1))); }
                else {
                    for (int j = i + 1; j < Math.min(i + 3, lines.size()); j++) {
                        Matcher m2 = BOX_DIMS.matcher(lines.get(j));
                        if (m2.find()) { f.setBoxSize(tidyDims(m2.group(1))); break; }
                    }
                }
            }
        }
    }

    // ── consignee / buyer / ports ────────────────────────────────────────
    private void extractShipping(List<String> lines, Fields f) {
        for (int i = 0; i < lines.size(); i++) {
            String up = lines.get(i).toUpperCase();

            // "PORT OF DISCHARGE FINAL DESTINATION" — both values land on the following line
            if (f.getPortOfDischarge() == null && up.contains("PORT OF DISCHARGE") && i + 1 < lines.size()) {
                f.setPortOfDischarge(stripBankColumn(lines.get(i + 1)));
            }
            // "VESSEL/FLIGHT NO. PORT OF LOADING ..." — value line holds mode then port
            if (f.getPortOfLoading() == null && up.contains("PORT OF LOADING") && i + 1 < lines.size()) {
                f.setPortOfLoading(stripBankColumn(lines.get(i + 1)));
            }
            if (f.getFinalDestination() == null && up.contains("FINAL DESTINATION") && i + 1 < lines.size()) {
                f.setFinalDestination(stripBankColumn(lines.get(i + 1)));
            }
            // CONSIGNEE block — the next few lines carry name + address
            if (f.getConsignee() == null && up.startsWith("CONSIGNEE")) {
                f.setConsignee(joinFollowing(lines, i + 1, 4));
            }
            if (f.getBuyer() == null && up.contains("BUYER(IF OTHER THAN CONSIGNEE)")) {
                f.setBuyer(joinFollowing(lines, i + 1, 4));
            }
        }
    }

    /** Drops the bank/branch column that extraction merges into the port value line. */
    private static String stripBankColumn(String line) {
        if (line == null) return null;
        String cleaned = PORT_NOISE.matcher(line.trim()).replaceAll("").trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    /** Collects every distinct PO number the invoice lists, in the order they appear. */
    private void extractPoNumbers(List<String> lines, Fields f) {
        List<String> found = new ArrayList<>();
        for (String line : lines) {
            String up = line.toUpperCase();
            // "PO.SR.No." is the PO serial, not a PO number
            if (up.replaceAll("\\s", "").contains("PO.SR.NO")) continue;
            Matcher m = PO_NO.matcher(line);
            while (m.find()) {
                String po = m.group(1).trim().toUpperCase();
                if (!po.isEmpty() && !found.contains(po)) found.add(po);
            }
        }
        f.setPoNumbers(found);
    }

    private String joinFollowing(List<String> lines, int from, int count) {
        List<String> picked = new ArrayList<>();
        for (int i = from; i < Math.min(from + count, lines.size()); i++) {
            String l = lines.get(i).trim();
            String up = l.toUpperCase();
            if (up.startsWith("COUNTRY OF") || up.startsWith("PRECARRIAGE")
                || up.startsWith("PORT OF") || up.startsWith("KIND ATTN")) break;
            picked.add(l);
        }
        return picked.isEmpty() ? null : String.join(" ", picked);
    }

    // ── helpers ──────────────────────────────────────────────────────────
    private Double largestAmountOn(String line) {
        List<Double> nums = new ArrayList<>();
        Matcher m = AMOUNT.matcher(line);
        while (m.find()) {
            try { nums.add(Double.parseDouble(m.group(1).replace(",", ""))); } catch (NumberFormatException ignored) { }
        }
        return nums.stream().max(Double::compare).orElse(null);
    }

    private static Double parseNum(String s) {
        if (s == null) return null;
        try { return Double.parseDouble(s.replace(",", "").replaceAll("\\.$", "")); }
        catch (NumberFormatException e) { return null; }
    }

    /** Normalises 14'' X 14'' X 8'' and 23"X21"X23" to a comparable 14X14X8 form. */
    private static String tidyDims(String s) {
        return s.replaceAll("[''\"”’\\s]", "").toUpperCase();
    }

    private static double round(double v) { return Math.round(v * 100.0) / 100.0; }
}
