package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.ArchiveSplitDTO;
import com.ameya.invoicetracker.exception.BadRequestException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Reads the export invoice archive on the shared drive and files PO-wise splits into it.
 *
 * The archive is a folder per invoice — "INV 26221 TRILLIUM VALVES USA SEA" — holding the
 * commercial invoice, the packing list, scans and so on. Splits belong in a SPLIT folder inside it,
 * which is the convention the archive already uses.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ExportArchiveService {

    @Value("${app.export-archive.root:}")          private String archiveRoot;
    @Value("${app.export-archive.split-folder:SPLIT}") private String splitFolder;
    @Value("${app.export-archive.staging-dir:./uploads/split-staging}") private String stagingDir;

    /** Documents in an invoice folder that are not the commercial invoice. */
    private static final Pattern NOT_THE_INVOICE =
            Pattern.compile("^(TAX|PACKAGING|PACKING|SCAN|E[ -]?WAY|FUMIGATION|SHIPPING|COO|CERTIFICATE)",
                    Pattern.CASE_INSENSITIVE);

    // ── browsing ─────────────────────────────────────────────────────────

    /** Financial years in the archive, newest first. */
    public List<String> years() {
        return childNames(root()).stream().sorted(Comparator.reverseOrder()).toList();
    }

    /** Month folders of one year, in the archive's own order ("1 April", "2 MAY" …). */
    public List<String> months(String year) {
        return childNames(resolve(root(), year));
    }

    // ── scanning ─────────────────────────────────────────────────────────

    /** Reads every invoice folder of a month and reports what splitting would produce. */
    public ArchiveSplitDTO scan(String year, String month) {
        Path dir = resolve(resolve(root(), year), month);
        List<ArchiveSplitDTO.Invoice> invoices = new ArrayList<>();

        for (String folder : childNames(dir)) {
            Path invoiceDir = dir.resolve(folder);
            ArchiveSplitDTO.Invoice row = ArchiveSplitDTO.Invoice.builder()
                    .folder(folder)
                    .party(partyOf(folder))
                    .existingSplits(countSplits(invoiceDir))
                    .build();

            Path pdf = commercialInvoiceIn(invoiceDir);
            if (pdf == null) {
                row.setProblem("No commercial invoice PDF in this folder");
                invoices.add(row);
                continue;
            }
            try (PDDocument doc = PDDocument.load(pdf.toFile())) {
                InvoiceSplitEngine.Source s = InvoiceSplitEngine.parse(doc);
                List<InvoiceSplitEngine.Group> groups = InvoiceSplitEngine.groups(s);
                List<String> problems = InvoiceSplitEngine.validate(s, groups);

                row.setInvoiceNumber(s.invoiceNumber);
                row.setCurrency(s.currency);
                row.setPoCount(groups.size());
                row.setItemCount(s.items.size());
                row.setTotal(round(s.grandTotal));
                row.setPoNumbers(groups.stream().map(g -> g.po).toList());
                if (!problems.isEmpty()) row.setProblem(problems.get(0));
                else row.setNeedsSplit(groups.size() > 1 && row.getExistingSplits() == 0);
            } catch (Exception e) {
                row.setProblem(reason(e));
            }
            invoices.add(row);
        }

        boolean writable = canWrite(dir);
        return ArchiveSplitDTO.builder()
                .year(year).month(month).root(dir.toString())
                .canWriteToArchive(writable)
                .stagingDir(writable ? null : Paths.get(stagingDir).toAbsolutePath().normalize().toString())
                .note(writable ? null
                        : "This server can read the archive but not write to it, so files are saved"
                        + " to a staging folder here instead. Granting the server write permission on"
                        + " the share makes the save go straight to the archive.")
                .invoices(invoices)
                .build();
    }

    // ── generating ───────────────────────────────────────────────────────

    /**
     * Splits the chosen invoices and files them. Each invoice is handled on its own, so one that
     * cannot be read does not stop the rest, and nothing is written unless the parts add back up
     * to the invoice total.
     */
    public ArchiveSplitDTO generate(String year, String month, List<String> folders, boolean overwrite) {
        if (folders == null || folders.isEmpty())
            throw new BadRequestException("No invoices were selected");

        Path dir = resolve(resolve(root(), year), month);
        boolean writable = canWrite(dir);
        List<ArchiveSplitDTO.Invoice> results = new ArrayList<>();

        for (String folder : folders) {
            Path invoiceDir = dir.resolve(folder);
            ArchiveSplitDTO.Invoice row = ArchiveSplitDTO.Invoice.builder()
                    .folder(folder).party(partyOf(folder)).build();
            if (!Files.isDirectory(invoiceDir)) {
                row.setOutcome("FAILED");
                row.setProblem("No such invoice folder");
                results.add(row);
                continue;
            }
            Path pdf = commercialInvoiceIn(invoiceDir);
            if (pdf == null) {
                row.setOutcome("FAILED");
                row.setProblem("No commercial invoice PDF in this folder");
                results.add(row);
                continue;
            }

            List<Path> written = new ArrayList<>();
            try (PDDocument doc = PDDocument.load(pdf.toFile())) {
                InvoiceSplitEngine.Source s = InvoiceSplitEngine.parse(doc);
                List<InvoiceSplitEngine.Group> groups = InvoiceSplitEngine.groups(s);
                List<String> problems = InvoiceSplitEngine.validate(s, groups);

                row.setInvoiceNumber(s.invoiceNumber);
                row.setCurrency(s.currency);
                row.setPoCount(groups.size());
                row.setTotal(round(s.grandTotal));

                if (!problems.isEmpty()) throw new BadRequestException(problems.get(0));
                if (groups.size() < 2) {
                    row.setOutcome("SKIPPED");
                    row.setProblem("Only one purchase order — a split would just copy the invoice");
                    results.add(row);
                    continue;
                }

                Path target = writable
                        ? invoiceDir.resolve(splitFolder)
                        : Paths.get(stagingDir, year, month, folder, splitFolder);
                if (!overwrite && Files.isDirectory(target) && hasFiles(target)) {
                    row.setOutcome("SKIPPED");
                    row.setExistingSplits(countFiles(target));
                    row.setProblem("Already has split files — tick Replace to rewrite them");
                    results.add(row);
                    continue;
                }
                Files.createDirectories(target);

                for (InvoiceSplitEngine.Group g : groups) {
                    String name = InvoiceSplitService.splitFileName(
                            pdf.getFileName().toString(), s.invoiceNumber, g.suffix);
                    Path out = target.resolve(name);
                    Files.write(out, InvoiceSplitEngine.render(s, g));
                    written.add(out);
                }
                row.setOutcome("WRITTEN");
                row.setWritten(written.size());
                log.info("Split {} of {}/{} into {} files at {}",
                        s.invoiceNumber, year, month, written.size(), target);

            } catch (Exception e) {
                // A part-written folder is worse than none, so take back what this one wrote
                for (Path p : written) {
                    try { Files.deleteIfExists(p); } catch (Exception ignored) { }
                }
                row.setOutcome("FAILED");
                row.setProblem(reason(e));
                log.warn("Could not split {} in {}/{}: {}", folder, year, month, reason(e));
            }
            results.add(row);
        }

        return ArchiveSplitDTO.builder()
                .year(year).month(month).root(dir.toString())
                .canWriteToArchive(writable)
                .stagingDir(writable ? null : Paths.get(stagingDir).toAbsolutePath().normalize().toString())
                .note(writable ? null
                        : "Saved to the staging folder on this server because the archive share is"
                        + " read-only to the service account.")
                .invoices(results)
                .build();
    }

    // ── helpers ──────────────────────────────────────────────────────────

    private Path root() {
        if (archiveRoot == null || archiveRoot.isBlank())
            throw new BadRequestException("No export archive folder is configured");
        Path p = Paths.get(archiveRoot);
        if (!Files.isDirectory(p))
            throw new BadRequestException("The export archive is not reachable: " + archiveRoot);
        return p;
    }

    /** Guards against a folder name being used to climb out of the archive. */
    private Path resolve(Path parent, String child) {
        if (child == null || child.isBlank() || child.contains("..")
                || child.contains("/") || child.contains("\\"))
            throw new BadRequestException("Invalid folder name: " + child);
        Path p = parent.resolve(child).normalize();
        if (!p.startsWith(parent) || !Files.isDirectory(p))
            throw new BadRequestException("No such folder: " + child);
        return p;
    }

    private List<String> childNames(Path dir) {
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir)) {
            List<String> out = new ArrayList<>();
            for (Path p : s) if (Files.isDirectory(p)) out.add(p.getFileName().toString());
            out.sort(String.CASE_INSENSITIVE_ORDER);
            return out;
        } catch (IOException e) {
            throw new BadRequestException("Could not read " + dir + " — " + reason(e));
        }
    }

    /**
     * The commercial invoice in an invoice folder: the PDF named like the folder and not one of the
     * other documents filed with it. Where more than one qualifies the largest is skipped, since a
     * scan sits beside the real thing.
     */
    private Path commercialInvoiceIn(Path dir) {
        List<Path> candidates = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.{pdf,PDF}")) {
            for (Path p : s) {
                String n = p.getFileName().toString();
                if (!n.toUpperCase().startsWith("INV")) continue;
                if (NOT_THE_INVOICE.matcher(n).find()) continue;
                candidates.add(p);
            }
        } catch (IOException e) {
            return null;
        }
        if (candidates.isEmpty()) return null;
        candidates.sort(Comparator.comparingLong(p -> {
            try { return Files.size(p); } catch (IOException e) { return Long.MAX_VALUE; }
        }));
        return candidates.get(0);
    }

    private int countSplits(Path invoiceDir) {
        return countFiles(invoiceDir.resolve(splitFolder));
    }

    private int countFiles(Path dir) {
        if (!Files.isDirectory(dir)) return 0;
        try (DirectoryStream<Path> s = Files.newDirectoryStream(dir, "*.{pdf,PDF}")) {
            int n = 0;
            for (Path ignored : s) n++;
            return n;
        } catch (IOException e) {
            return 0;
        }
    }

    private boolean hasFiles(Path dir) { return countFiles(dir) > 0; }

    /** Finds out whether the share will actually accept a write, rather than assuming. */
    private boolean canWrite(Path dir) {
        Path probe = dir.resolve(".dispatch-tracker-write-probe");
        try {
            Files.createDirectory(probe);
            Files.delete(probe);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /** "INV 26221 TRILLIUM VALVES USA SEA" -> "TRILLIUM VALVES USA SEA". */
    static String partyOf(String folder) {
        String s = folder.trim();
        if (s.toUpperCase().startsWith("INV")) s = s.substring(3).trim();
        int i = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) i++;
        return s.substring(i).trim();
    }

    private static Double round(double d) { return Math.round(d * 100.0) / 100.0; }

    private static String reason(Exception e) {
        String m = e.getMessage();
        return (m == null || m.isBlank()) ? e.getClass().getSimpleName() : m;
    }
}
