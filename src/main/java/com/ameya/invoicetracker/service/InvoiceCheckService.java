package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.InvoiceCheckDTO;
import com.ameya.invoicetracker.entity.FileStorage;
import com.ameya.invoicetracker.entity.InvoicePdfData;
import com.ameya.invoicetracker.entity.WorkOrder;
import com.ameya.invoicetracker.repository.FileStorageRepository;
import com.ameya.invoicetracker.repository.InvoicePdfDataRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the upload checklist for a commercial invoice PDF.
 *
 * Amounts, weights, packing and the invoice number are checked against the DL itself.
 * Consignee, buyer and ports have no DL-side source, so they are checked against the
 * same party's previous invoice on the same shipment mode; with no previous invoice
 * those rows are skipped rather than failed.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InvoiceCheckService {

    private static final double MONEY_TOLERANCE  = 1.00;   // rupees/dollars
    private static final double WEIGHT_TOLERANCE = 0.05;   // kg

    private final InvoicePdfExtractService extractService;
    private final DispatchedRowsService dispatchedRows;
    private final InvoicePdfDataRepository invoicePdfDataRepository;
    private final FileStorageRepository fileStorageRepository;
    private final TallyCustomDataService customData;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Parses the PDF and builds the checklist without saving anything. */
    public Result check(WorkOrder wo, byte[] pdfBytes) {
        InvoicePdfExtractService.Fields f = extractService.extract(pdfBytes);
        InvoiceCheckDTO dto = InvoiceCheckDTO.builder()
                .documentType(f.getDocumentType())
                .invoiceNumberInPdf(f.getInvoiceNumber())
                .items(new ArrayList<>())
                .build();

        if (f.getNote() != null && !f.anyFound()) {
            dto.setApplicable(false);
            dto.setNote(f.getNote());
            return new Result(dto, f, null);
        }
        if (!f.isCommercial()) {
            dto.setApplicable(false);
            dto.setNote("TAX".equals(f.getDocumentType())
                    ? "Domestic tax invoice — the export checklist does not apply"
                    : "Not recognised as a commercial invoice — checklist skipped");
            return new Result(dto, f, null);
        }
        dto.setApplicable(true);

        String party = resolvePartyName(wo);
        String mode  = wo.getShipmentMode() == null ? "" : wo.getShipmentMode().trim().toUpperCase();

        InvoicePdfData previous = invoicePdfDataRepository
                .findPreviousForParty(party, mode, wo.getId())
                .stream().findFirst().orElse(null);
        if (previous != null) dto.setComparedWithInvoice(previous.getInvoiceNumber());

        List<InvoiceCheckDTO.Item> items = dto.getItems();
        checkDespAmount(wo, f, items);
        checkInvoiceNumber(wo, f, items);
        checkPoNumbers(wo, f, items);
        checkPacking(wo, f, items);
        checkAgainstPrevious(f, previous, mode, items);

        tally(dto);
        return new Result(dto, f, party);
    }

    /** Runs the checklist and records it, so the DL keeps showing the outcome afterwards. */
    public InvoiceCheckDTO checkAndRecord(WorkOrder wo, byte[] pdfBytes, Long fileStorageId) {
        Result r = check(wo, pdfBytes);
        try {
            InvoicePdfExtractService.Fields f = r.fields();
            // Re-checking the same PDF rewrites its row rather than adding another one
            Optional<InvoicePdfData> existing = fileStorageId == null ? Optional.empty()
                    : invoicePdfDataRepository
                        .findTopByWorkOrderIdAndFileStorageIdOrderByIdDesc(wo.getId(), fileStorageId);
            InvoicePdfData row = InvoicePdfData.builder()
                    .id(existing.map(InvoicePdfData::getId).orElse(null))
                    .createdAt(existing.map(InvoicePdfData::getCreatedAt).orElse(null))
                    .workOrderId(wo.getId())
                    .fileStorageId(fileStorageId)
                    .partyTallyName(r.partyName())
                    .shipmentMode(wo.getShipmentMode() == null ? null : wo.getShipmentMode().trim().toUpperCase())
                    .invoiceNumber(f.getInvoiceNumber())
                    .goodsTotal(f.getGoodsTotal()).grandTotal(f.getGrandTotal()).taxTotal(f.getTaxTotal())
                    .netWeight(f.getNetWeight()).grossWeight(f.getGrossWeight())
                    .boxSize(f.getBoxSize()).boxType(f.getBoxType()).noOfPacks(f.getNoOfPacks())
                    .consignee(trim(f.getConsignee(), 600)).buyer(trim(f.getBuyer(), 600))
                    .portOfLoading(trim(f.getPortOfLoading(), 300))
                    .portOfDischarge(trim(f.getPortOfDischarge(), 300))
                    .finalDestination(trim(f.getFinalDestination(), 300))
                    .documentType(f.getDocumentType())
                    .allPassed(r.dto().isAllPassed())
                    .failedCount(r.dto().getFailedCount())
                    .resultJson(trim(objectMapper.writeValueAsString(r.dto()), 4000))
                    .build();
            invoicePdfDataRepository.save(row);
        } catch (Exception e) {
            // Recording the outcome must never stop the upload itself
            log.warn("Could not record invoice check for WO {}: {}", wo.getId(), e.getMessage());
        }
        return r.dto();
    }

    // ── individual checks ────────────────────────────────────────────────

    private void checkDespAmount(WorkOrder wo, InvoicePdfExtractService.Fields f, List<InvoiceCheckDTO.Item> items) {
        Optional<FileStorage> excel = fileStorageRepository
                .findTopActiveByWorkOrderIdAndFileType(wo.getId(), FileStorage.FileType.EXCEL);
        // Read the total out of the Excel rather than trusting the figure stored at upload:
        // totals saved before the dispatched-row parser was fixed cover the whole order book.
        Double dlAmount = excel.map(FileStorage::getFilePath).map(dispatchedRows::total).orElse(null);
        if (dlAmount == null) dlAmount = excel.map(FileStorage::getAmountTotal).orElse(null);
        Integer version = excel.map(FileStorage::getVersion).orElse(null);
        Double pdfAmount = f.comparableTotal();

        String label = "DESP. AMT." + (version != null ? " (DL v" + version + ")" : "");
        if (dlAmount == null) {
            items.add(skip("despAmt", label, null, money(pdfAmount),
                    "DL has no DESP. AMT. recorded — open Invoice View on the Excel once", "DL"));
        } else if (pdfAmount == null) {
            items.add(skip("despAmt", label, money(dlAmount), null, "No total found in the PDF", "DL"));
        } else {
            boolean ok = Math.abs(pdfAmount - dlAmount) < MONEY_TOLERANCE;
            items.add(item("despAmt", label, money(dlAmount), money(pdfAmount), ok,
                    ok ? null : "Differs by " + money(pdfAmount - dlAmount), "DL"));
        }
    }

    private void checkInvoiceNumber(WorkOrder wo, InvoicePdfExtractService.Fields f, List<InvoiceCheckDTO.Item> items) {
        String onDl  = wo.getInvoiceNumber();
        String onPdf = f.getInvoiceNumber();
        if (onDl == null || onDl.isBlank()) {
            items.add(skip("invoiceNumber", "Invoice Number", null, onPdf,
                    "No invoice number entered on the DL yet", "DL"));
        } else if (onPdf == null) {
            items.add(skip("invoiceNumber", "Invoice Number", onDl, null, "Not found in the PDF", "DL"));
        } else {
            // The DL field sometimes carries the number inside a phrase ("INV 26224 TRILLIUM USA"),
            // so fall back to comparing the invoice numbers themselves.
            boolean exact = loose(onDl).equals(loose(onPdf));
            Set<String> dlNums = invoiceNumbers(onDl), pdfNums = invoiceNumbers(onPdf);
            boolean ok = exact || (!dlNums.isEmpty() && dlNums.equals(pdfNums));
            items.add(item("invoiceNumber", "Invoice Number", onDl, onPdf, ok,
                    !ok ? "Invoice number on the DL does not match the PDF"
                        : exact ? null : "Same number, with extra text on the DL", "DL"));
        }
    }

    /**
     * The invoice must carry exactly the DL's PO numbers — all of them, and nothing else.
     * Picking the wrong PO in Tally is otherwise invisible until the customer rejects it.
     * This compares the two sets rather than matching PO per part line.
     */
    private void checkPoNumbers(WorkOrder wo, InvoicePdfExtractService.Fields f, List<InvoiceCheckDTO.Item> items) {
        Set<String> dlPos = dlPoNumbers(wo);
        Set<String> pdfPos = new LinkedHashSet<>();
        for (String p : f.getPoNumbers()) pdfPos.add(normPo(p));
        pdfPos.remove("");

        if (dlPos.isEmpty()) {
            items.add(skip("poNumbers", "PO Numbers", null, join(pdfPos),
                    "No PO numbers found in the DL's Excel", "DL"));
            return;
        }
        if (pdfPos.isEmpty()) {
            items.add(skip("poNumbers", "PO Numbers", join(dlPos), null,
                    "No PO numbers found in the PDF", "DL"));
            return;
        }

        List<String> missing = dlPos.stream().filter(p -> !pdfPos.contains(p)).toList();
        List<String> extra   = pdfPos.stream().filter(p -> !dlPos.contains(p)).toList();

        boolean ok = missing.isEmpty() && extra.isEmpty();
        String note = null;
        if (!ok) {
            List<String> bits = new ArrayList<>();
            if (!extra.isEmpty())   bits.add("not on the DL: " + String.join(", ", extra));
            if (!missing.isEmpty()) bits.add("missing from the invoice: " + String.join(", ", missing));
            note = String.join(" · ", bits);
        }
        items.add(item("poNumbers", "PO Numbers", join(dlPos), join(pdfPos), ok, note, "DL"));
    }

    /**
     * Distinct PO numbers on the DL's latest Excel version, taken from the rows actually
     * being dispatched. The master sheet holds the customer's whole open order book, so
     * every row would otherwise be counted — one DL came back with 113 POs instead of 4.
     */
    private Set<String> dlPoNumbers(WorkOrder wo) {
        try {
            Optional<FileStorage> excel = fileStorageRepository
                    .findTopActiveByWorkOrderIdAndFileType(wo.getId(), FileStorage.FileType.EXCEL);
            if (excel.isEmpty()) return new LinkedHashSet<>();
            return dispatchedRows.poNumbers(excel.get().getFilePath());
        } catch (Exception e) {
            log.warn("Could not read PO numbers from the Excel for WO {}: {}", wo.getId(), e.getMessage());
            return new LinkedHashSet<>();
        }
    }

    private static String normPo(String s) {
        return s == null ? "" : s.trim().toUpperCase().replaceAll("\\s+", "");
    }

    private static String join(Collection<String> values) {
        return values == null || values.isEmpty() ? null : String.join(", ", values);
    }

    private void checkPacking(WorkOrder wo, InvoicePdfExtractService.Fields f, List<InvoiceCheckDTO.Item> items) {
        Packing dl = parsePacking(wo.getPackagingDetails());

        addNumeric(items, "grossWeight", "Gross Weight (kg)", dl.gross, f.getGrossWeight(), WEIGHT_TOLERANCE);
        addNumeric(items, "netWeight",   "Net Weight (kg)",   dl.net,   f.getNetWeight(),   WEIGHT_TOLERANCE);

        // Box size — compared with punctuation and spacing removed (23"X21"X23" vs 23X21X23)
        if (dl.boxSize == null) {
            items.add(skip("boxSize", "Box Size", null, f.getBoxSize(), "Not recorded in the DL's Box Details", "DL"));
        } else if (!isDimensions(dl.boxSize)) {
            // Multi-box DLs record "AS PER PACKINGLIST" rather than a size — nothing to compare
            items.add(skip("boxSize", "Box Size", dl.boxSize, f.getBoxSize(),
                    "DL does not give a single box size", "DL"));
        } else if (f.getBoxSize() == null) {
            items.add(skip("boxSize", "Box Size", dl.boxSize, null, "Not printed on the invoice", "DL"));
        } else {
            boolean ok = dims(dl.boxSize).equals(dims(f.getBoxSize()));
            items.add(item("boxSize", "Box Size", dl.boxSize, f.getBoxSize(), ok,
                    ok ? null : "Box size differs", "DL"));
        }

        // No. of packs — the DL records it as part of the box type, e.g. "01 WOODEN BOX"
        if (dl.packs == null) {
            items.add(skip("noOfPacks", "No. of Packs", null, str(f.getNoOfPacks()),
                    "Not recorded in the DL's Box Details", "DL"));
        } else if (f.getNoOfPacks() == null) {
            items.add(skip("noOfPacks", "No. of Packs", str(dl.packs), null, "Not printed on the invoice", "DL"));
        } else {
            boolean ok = dl.packs.equals(f.getNoOfPacks());
            items.add(item("noOfPacks", "No. of Packs", str(dl.packs), str(f.getNoOfPacks()), ok,
                    ok ? null : "Pack count differs", "DL"));
        }
    }

    private void checkAgainstPrevious(InvoicePdfExtractService.Fields f, InvoicePdfData prev,
                                      String mode, List<InvoiceCheckDTO.Item> items) {
        String ref = prev == null ? null : ("invoice " + nvl(prev.getInvoiceNumber(), "—") + ", " + mode);

        addAgainstPrevious(items, "consignee", "Consignee", prev == null ? null : prev.getConsignee(),
                f.getConsignee(), ref);
        addAgainstPrevious(items, "buyer", "Buyer", prev == null ? null : prev.getBuyer(),
                f.getBuyer(), ref);
        addAgainstPrevious(items, "portOfDischarge", "Port of Discharge",
                prev == null ? null : prev.getPortOfDischarge(), f.getPortOfDischarge(), ref);
    }

    private void addAgainstPrevious(List<InvoiceCheckDTO.Item> items, String key, String label,
                                    String previous, String current, String ref) {
        if (previous == null) {
            items.add(skip(key, label, null, current,
                    ref == null ? "No earlier invoice for this party and mode to compare with"
                                : "Not recorded on the previous invoice", "PREVIOUS_INVOICE"));
            return;
        }
        if (current == null) {
            items.add(skip(key, label, previous, null, "Not found in this PDF", "PREVIOUS_INVOICE"));
            return;
        }
        if (loose(previous).equals(loose(current))) {
            items.add(item(key, label, previous, current, true, null, "PREVIOUS_INVOICE"));
            return;
        }
        // Tally prints the same consignee with different wording over time ("USA" one month,
        // "UNITED STATES" the next), and a two-column invoice layout bleeds the buyer block
        // into the consignee block on extraction. Only flag it when the party or port is
        // genuinely a different one.
        double overlap = overlap(previous, current);
        boolean ok = overlap >= PARTY_OVERLAP;
        items.add(item(key, label, previous, current, ok,
                ok ? "Same party as " + ref + " — only the wording differs" : "Differs from " + ref,
                "PREVIOUS_INVOICE"));
    }

    private void addNumeric(List<InvoiceCheckDTO.Item> items, String key, String label,
                            Double expected, Double found, double tolerance) {
        if (expected == null) {
            items.add(skip(key, label, null, num(found), "Not recorded in the DL's Box Details", "DL"));
        } else if (found == null) {
            items.add(skip(key, label, num(expected), null, "Not printed on the invoice", "DL"));
        } else {
            boolean ok = Math.abs(expected - found) <= tolerance;
            items.add(item(key, label, num(expected), num(found), ok,
                    ok ? null : "Differs by " + num(found - expected), "DL"));
        }
    }

    // ── DL-side packing text ─────────────────────────────────────────────

    private static final Pattern DL_NET   = Pattern.compile("NET\\s*WT\\.?\\s*[:\\-]?\\s*([\\d]+(?:[.,][\\d]+)?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DL_GROSS_TOTAL = Pattern.compile("TOTAL\\s*GR\\.?\\s*\\.?\\s*WT\\.?\\s*[:\\-]?\\s*([\\d]+(?:[.,][\\d]+)?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DL_GROSS = Pattern.compile("GR(?:OSS)?\\.?\\s*WT\\.?\\s*[:\\-]?\\s*([\\d]+(?:[.,][\\d]+)?)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DL_BOXSIZE = Pattern.compile("BOX\\s*SIZE\\s*[-:]\\s*([^\\n\\r]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DL_PACKS = Pattern.compile("NO\\.?\\s*OF\\s*BOXES\\s*[:\\-]?\\s*(\\d{1,3})", Pattern.CASE_INSENSITIVE);

    private record Packing(Double net, Double gross, String boxSize, Integer packs) { }

    /** Mirrors the Box Details parsing the invoice modal already does on the client. */
    private Packing parsePacking(String text) {
        if (text == null || text.isBlank()) return new Packing(null, null, null, null);
        Double net = null, gross = null; String boxSize = null; Integer packs = null;

        Matcher m = DL_NET.matcher(text);
        if (m.find()) net = parseNum(m.group(1));

        m = DL_GROSS_TOTAL.matcher(text);
        if (m.find()) gross = parseNum(m.group(1));
        else { m = DL_GROSS.matcher(text); if (m.find()) gross = parseNum(m.group(1)); }

        m = DL_BOXSIZE.matcher(text);
        if (m.find()) boxSize = m.group(1).trim().replaceAll("\\s+", " ");

        m = DL_PACKS.matcher(text);
        if (m.find()) { try { packs = Integer.parseInt(m.group(1)); } catch (NumberFormatException ignored) { } }

        return new Packing(net, gross, boxSize, packs);
    }

    private String resolvePartyName(WorkOrder wo) {
        String[] match = customData.matchParty(wo.getCustomerName());
        return match != null && !match[0].isBlank() ? match[0] : wo.getCustomerName();
    }

    // ── helpers ──────────────────────────────────────────────────────────

    public record Result(InvoiceCheckDTO dto, InvoicePdfExtractService.Fields fields, String partyName) { }

    private void tally(InvoiceCheckDTO dto) {
        int pass = 0, fail = 0, skip = 0;
        for (InvoiceCheckDTO.Item i : dto.getItems()) {
            switch (i.getStatus()) {
                case "PASS" -> pass++;
                case "FAIL" -> fail++;
                default     -> skip++;
            }
        }
        dto.setPassedCount(pass);
        dto.setFailedCount(fail);
        dto.setSkippedCount(skip);
        dto.setAllPassed(fail == 0);
    }

    private static InvoiceCheckDTO.Item item(String key, String label, String expected, String found,
                                             boolean ok, String note, String source) {
        return InvoiceCheckDTO.Item.builder().key(key).label(label).expected(expected).found(found)
                .status(ok ? "PASS" : "FAIL").note(note).source(source).build();
    }

    private static InvoiceCheckDTO.Item skip(String key, String label, String expected, String found,
                                             String note, String source) {
        return InvoiceCheckDTO.Item.builder().key(key).label(label).expected(expected).found(found)
                .status("SKIP").note(note).source(source).build();
    }

    /** Case/punctuation/space-insensitive comparison for names, addresses and ports. */
    private static String loose(String s) {
        return s == null ? "" : s.toUpperCase().replaceAll("[^A-Z0-9]", "");
    }

    // ── tolerant party / port matching ───────────────────────────────────

    /** Share of the shorter value's words that the longer one also carries, to call it a match. */
    private static final double PARTY_OVERLAP = 0.60;

    /** Legal-form and filler words that say nothing about which party this is. */
    private static final Set<String> NOISE = Set.of(
            "LTD", "LIMITED", "LTDA", "INC", "INCORPORATED", "LLC", "LLP", "PLC", "GMBH", "AG", "KG",
            "CO", "COMPANY", "CORP", "CORPORATION", "PVT", "PRIVATE", "SA", "SRL", "BV", "NV", "PTE",
            "THE", "AND", "OF", "NO", "ZIP", "PIN", "CODE", "TAX", "ID", "STATE", "SUITE", "FLOOR");

    /** Country names Tally writes inconsistently between invoices. */
    private static final String[][] COUNTRY_ALIASES = {
            { "UNITED\\s+STATES\\s+OF\\s+AMERICA|UNITED\\s+STATES|U\\.?S\\.?A\\.?|\\bUSA\\b|\\bUS\\b", " USCOUNTRY " },
            { "UNITED\\s+KINGDOM|GREAT\\s+BRITAIN|\\bU\\.?K\\.?\\b|\\bENGLAND\\b|\\bGB\\b",            " UKCOUNTRY " },
            { "UNITED\\s+ARAB\\s+EMIRATES|\\bUAE\\b",                                                  " AECOUNTRY " },
            { "\\bBRASIL\\b|\\bBRAZIL\\b",                                                             " BRCOUNTRY " },
            { "\\bDEUTSCHLAND\\b|\\bGERMANY\\b",                                                       " DECOUNTRY " },
            { "\\bNETHERLANDS\\b|\\bHOLLAND\\b",                                                       " NLCOUNTRY " },
    };

    /**
     * How much of the shorter value the longer one covers, 0..1. Words are compared as a set,
     * so a block repeated by the PDF extraction counts once, and plurals and country spellings
     * are folded together first.
     */
    private static double overlap(String a, String b) {
        Set<String> wa = words(a), wb = words(b);
        if (wa.isEmpty() || wb.isEmpty()) return 0;
        Set<String> smaller = wa.size() <= wb.size() ? wa : wb;
        Set<String> larger  = smaller == wa ? wb : wa;
        int shared = 0;
        for (String w : smaller) if (larger.contains(w)) shared++;
        return (double) shared / smaller.size();
    }

    /** Distinct meaningful words of a party name, address or port. */
    private static Set<String> words(String s) {
        if (s == null) return Set.of();
        String t = s.toUpperCase();
        for (String[] alias : COUNTRY_ALIASES) t = t.replaceAll(alias[0], alias[1]);
        Set<String> out = new LinkedHashSet<>();
        for (String w : t.replaceAll("[^A-Z0-9]+", " ").trim().split("\\s+")) {
            if (w.isEmpty() || NOISE.contains(w)) continue;
            out.add(singular(w));
        }
        return out;
    }

    /** PUMPS/PUMP and SERVICES/SERVICE are the same word for matching purposes. */
    private static String singular(String w) {
        return (w.length() >= 5 && w.endsWith("S") && !w.endsWith("SS")) ? w.substring(0, w.length() - 1) : w;
    }

    /** 14"X14"X08" and 14X14X8 are the same box, so each dimension drops its leading zeros. */
    private static String dims(String s) {
        if (s == null) return "";
        String[] parts = s.toUpperCase().replaceAll("[^0-9X]", "").split("X", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].replaceFirst("^0+(?=\\d)", "");
            if (i > 0) sb.append('X');
            sb.append(p);
        }
        return sb.toString();
    }

    private static final Pattern INVOICE_DIGITS = Pattern.compile("\\d{4,}");

    /** The 4-or-more-digit numbers in a value, which is what an invoice number actually is. */
    private static Set<String> invoiceNumbers(String s) {
        Set<String> out = new LinkedHashSet<>();
        if (s == null) return out;
        Matcher m = INVOICE_DIGITS.matcher(s);
        while (m.find()) out.add(m.group().replaceFirst("^0+(?=\\d)", ""));
        return out;
    }

    /** True for values like 14"X14"X08" — false for free text such as "AS PER PACKINGLIST". */
    private static boolean isDimensions(String s) {
        return s != null && s.matches(".*\\d.*[xX].*\\d.*");
    }

    private static Double parseNum(String s) {
        if (s == null) return null;
        try { return Double.parseDouble(s.replace(",", ".")); } catch (NumberFormatException e) { return null; }
    }

    private static String money(Double v) {
        return v == null ? null : String.format("%,.2f", v);
    }

    private static String num(Double v) {
        if (v == null) return null;
        return v == Math.floor(v) ? String.valueOf(v.longValue()) : String.format("%.2f", v);
    }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }
    private static String nvl(String s, String fallback) { return s == null || s.isBlank() ? fallback : s; }
    private static String trim(String s, int max) { return s == null ? null : (s.length() <= max ? s : s.substring(0, max)); }
}
