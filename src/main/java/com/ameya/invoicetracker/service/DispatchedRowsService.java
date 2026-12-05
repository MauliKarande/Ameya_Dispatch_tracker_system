package com.ameya.invoicetracker.service;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Service;

import java.io.FileInputStream;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Reads the rows a DL is actually dispatching, mirroring what the Invoice View shows.
 *
 * The master Excel lists a customer's whole open order book, so parsing every row gives
 * far more than the dispatch contains — a DL worth 4,410.80 came back as 170 lines worth
 * 620,280.68. The dispatched rows are the ones carrying a DESP. AMT. value, with hidden
 * rows and subtotal rows excluded, which is exactly how the Invoice View and the stored
 * DESP. AMT. total are derived.
 */
@Service
@Slf4j
public class DispatchedRowsService {

    private static final Pattern DASH = Pattern.compile("^[\\s\\-–—−]*$");

    @Getter
    public static class Row {
        private final int rowNumber;
        private final String poNo;
        private final String partNo;
        private final String despQty;
        private final double despAmt;
        Row(int rowNumber, String poNo, String partNo, String despQty, double despAmt) {
            this.rowNumber = rowNumber; this.poNo = poNo; this.partNo = partNo;
            this.despQty = despQty; this.despAmt = despAmt;
        }
    }

    /** Dispatched rows, or an empty list when the sheet's columns cannot be identified. */
    public List<Row> parse(String filePath) {
        List<Row> out = new ArrayList<>();
        try (FileInputStream fis = new FileInputStream(filePath);
             Workbook wb = WorkbookFactory.create(fis)) {

            DataFormatter fmt = new DataFormatter();
            FormulaEvaluator eval = wb.getCreationHelper().createFormulaEvaluator();
            eval.setIgnoreMissingWorkbooks(true);

            Sheet sheet = wb.getSheetAt(0);
            if (sheet == null) return out;

            Header header = findHeader(sheet, fmt, eval);
            if (header == null || header.despAmt < 0) {
                log.debug("No DESP. AMT. column found in {}", filePath);
                return out;
            }

            for (int r = header.dataStartRow; r <= sheet.getLastRowNum(); r++) {
                org.apache.poi.ss.usermodel.Row row = sheet.getRow(r);
                if (row == null || row.getZeroHeight()) continue;      // hidden rows are excluded

                String amtStr = cell(row, header.despAmt, fmt, eval);
                if (amtStr.isEmpty() || DASH.matcher(amtStr).matches() || "0".equals(amtStr.trim())) continue;

                // Subtotal/total lines carry an amount but little else
                int filled = 0;
                for (int c : header.all()) if (!cell(row, c, fmt, eval).isEmpty()) filled++;
                if (filled < 2) continue;

                Double amt = num(amtStr);
                if (amt == null) continue;

                out.add(new Row(
                        r + 1,
                        cell(row, header.po, fmt, eval),
                        cell(row, header.part, fmt, eval),
                        cell(row, header.despQty, fmt, eval),
                        amt));
            }
        } catch (Exception e) {
            log.warn("Could not read dispatched rows from {}: {}", filePath, e.getMessage());
        }
        return out;
    }

    /**
     * DESP. AMT. total of the dispatched rows — the same figure Invoice View shows.
     * Null when the sheet yields no dispatched rows, so callers can fall back.
     */
    public Double total(String filePath) {
        List<Row> rows = parse(filePath);
        if (rows.isEmpty()) return null;
        double sum = 0;
        for (Row r : rows) sum += r.getDespAmt();
        return Math.round(sum * 100.0) / 100.0;
    }

    /** Distinct PO numbers across the dispatched rows, in sheet order. */
    public Set<String> poNumbers(String filePath) {
        Set<String> pos = new LinkedHashSet<>();
        for (Row r : parse(filePath)) {
            String po = r.getPoNo() == null ? "" : r.getPoNo().trim().toUpperCase().replaceAll("\\s+", "");
            if (!po.isEmpty()) pos.add(po);
        }
        return pos;
    }

    // ── header detection (mirrors the Invoice View's column matching) ────

    private static class Header {
        int po = -1, part = -1, qty = -1, rate = -1, despQty = -1, despAmt = -1, dataStartRow;
        int[] all() {
            return Arrays.stream(new int[]{po, part, qty, rate, despQty, despAmt}).filter(c -> c >= 0).toArray();
        }
        int matched() { return all().length; }
    }

    private Header findHeader(Sheet sheet, DataFormatter fmt, FormulaEvaluator eval) {
        int lastRow = Math.min(sheet.getFirstRowNum() + 20, sheet.getLastRowNum());
        for (int r = sheet.getFirstRowNum(); r <= lastRow; r++) {
            org.apache.poi.ss.usermodel.Row row = sheet.getRow(r);
            if (row == null) continue;

            Header h = new Header();
            short lastCell = row.getLastCellNum();
            for (int c = 0; c < Math.max(lastCell, 0); c++) {
                // Headers are sometimes split across two rows
                String text = (cell(row, c, fmt, eval) + " " + cell(sheet.getRow(r + 1), c, fmt, eval)).trim();
                String up = text.toUpperCase();
                if (up.isEmpty()) continue;

                boolean desp = up.contains("DESP");
                if (h.despAmt < 0 && desp && up.contains("AMT"))                     h.despAmt = c;
                else if (h.despQty < 0 && desp && up.contains("QT") && !up.contains("AMT")) h.despQty = c;
                else if (h.po   < 0 && up.matches(".*P\\.?\\s*O\\b.*"))              h.po   = c;
                else if (h.part < 0 && up.contains("PART"))                          h.part = c;
                else if (h.qty  < 0 && (up.contains("QTY") || up.contains("QUANTITY")) && !desp) h.qty = c;
                else if (h.rate < 0 && up.contains("RATE"))                          h.rate = c;
            }

            if (h.matched() >= 4 && h.despAmt >= 0) {
                h.dataStartRow = r + 1;
                // Skip a second header row when the header is split over two
                String next = cell(sheet.getRow(r + 1), h.despAmt, fmt, eval).toUpperCase();
                if (next.contains("AMT") || next.contains("DESP")) h.dataStartRow = r + 2;
                return h;
            }
        }
        return null;
    }

    /**
     * These sheets pull values from another workbook over the network. That reference cannot
     * be resolved here, and POI returns the formula text rather than a value — whether or not
     * an evaluator is supplied. Formula cells are therefore read from the result Excel cached
     * when the file was last saved, which is the same value the Invoice View displays.
     */
    private String cell(org.apache.poi.ss.usermodel.Row row, int col, DataFormatter fmt, FormulaEvaluator eval) {
        if (row == null || col < 0) return "";
        Cell c = row.getCell(col);
        if (c == null) return "";
        try {
            if (c.getCellType() == CellType.FORMULA) {
                return switch (c.getCachedFormulaResultType()) {
                    case STRING  -> c.getRichStringCellValue().getString().trim();
                    case NUMERIC -> plain(c.getNumericCellValue());
                    case BOOLEAN -> String.valueOf(c.getBooleanCellValue());
                    default      -> "";
                };
            }
            return fmt.formatCellValue(c).trim();
        } catch (Exception e) {
            return "";
        }
    }

    /** Whole numbers without a trailing .0, so PO numbers compare as printed. */
    private static String plain(double v) {
        if (v == Math.floor(v) && !Double.isInfinite(v) && Math.abs(v) < 1e15)
            return String.valueOf((long) v);
        return new java.math.BigDecimal(v).setScale(4, java.math.RoundingMode.HALF_UP)
                .stripTrailingZeros().toPlainString();
    }

    private static Double num(String s) {
        try { return Double.parseDouble(s.replace(",", "").trim()); }
        catch (Exception e) { return null; }
    }
}
