package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.InvoiceSplitDTO;
import com.ameya.invoicetracker.entity.FileStorage;
import com.ameya.invoicetracker.entity.WorkOrder;
import com.ameya.invoicetracker.exception.BadRequestException;
import com.ameya.invoicetracker.exception.ResourceNotFoundException;
import com.ameya.invoicetracker.repository.FileStorageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Splits the invoice already attached to a dispatch list into one invoice per purchase order.
 *
 * The split files are stored against the same DL as ordinary attachments of type SPLIT, each one
 * pointing back at the invoice it came from. The uploaded invoice itself is only ever read.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InvoiceSplitService {

    private final FileStorageRepository fileStorageRepository;

    @Value("${app.upload.pdf-dir}")
    private String pdfUploadDir;

    static final String ONE_PO = "This invoice has only one PO, so it is not split — it is sent as it is";

    /** Number of purchase orders on the DL's invoice, or -1 if the invoice cannot be read. */
    public int poCount(WorkOrder wo) {
        try (PDDocument doc = PDDocument.load(new File(sourceInvoice(wo).getFilePath()))) {
            return InvoiceSplitEngine.groups(InvoiceSplitEngine.parse(doc)).size();
        } catch (Exception e) {
            return -1;
        }
    }

    // ── preview ──────────────────────────────────────────────────────────

    /** Reads the invoice and reports what the split would produce, without writing anything. */
    public InvoiceSplitDTO preview(WorkOrder wo) {
        FileStorage source = sourceInvoice(wo);
        List<FileStorage> existing = fileStorageRepository.findSplitsOf(source.getId());

        try (PDDocument doc = PDDocument.load(new File(source.getFilePath()))) {
            InvoiceSplitEngine.Source s = InvoiceSplitEngine.parse(doc);
            List<InvoiceSplitEngine.Group> groups = InvoiceSplitEngine.groups(s);
            List<String> problems = new ArrayList<>(InvoiceSplitEngine.validate(s, groups));
            // A one-PO invoice is already "per PO": it goes out as it is, never as a lone -A copy.
            if (groups.size() < 2) problems.add(ONE_PO);

            double splitTotal = 0;
            List<InvoiceSplitDTO.Part> parts = new ArrayList<>();
            for (InvoiceSplitEngine.Group g : groups) {
                splitTotal += g.total;
                FileStorage already = existing.stream()
                        .filter(f -> g.suffix.equals(f.getSplitSuffix())).findFirst().orElse(null);
                parts.add(InvoiceSplitDTO.Part.builder()
                        .suffix(g.suffix).poNumber(g.po).poDate(g.poDate)
                        .itemCount(g.items.size())
                        .qty(InvoiceSplitEngine.qty(g.qty))
                        .amount(round(g.total))
                        .fileName(splitFileName(source, s.invoiceNumber, g.suffix))
                        .fileId(already == null ? null : already.getId())
                        .downloadUrl(already == null ? null : "/api/files/download/" + already.getId())
                        .build());
            }

            return InvoiceSplitDTO.builder()
                    .sourceFileId(source.getId())
                    .sourceFileName(source.getOriginalFileName())
                    .invoiceNumber(s.invoiceNumber)
                    .currency(s.currency)
                    .commercialPages(s.pageCount)
                    .totalPagesInFile(doc.getNumberOfPages())
                    .itemCount(s.items.size())
                    .invoiceTotal(round(s.grandTotal))
                    .invoiceQty(InvoiceSplitEngine.qty(s.grandQty))
                    .splitTotal(round(splitTotal))
                    .difference(round(splitTotal - s.grandTotal))
                    .canGenerate(problems.isEmpty())
                    .alreadyExists(!existing.isEmpty())
                    .problems(problems)
                    .parts(parts)
                    .build();

        } catch (BadRequestException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Could not read invoice {} for splitting: {}", source.getFilePath(), e.toString());
            throw new BadRequestException("This invoice could not be read for splitting — " + reason(e));
        }
    }

    // ── generation ───────────────────────────────────────────────────────

    /**
     * Writes one invoice per purchase order and attaches them to the DL.
     *
     * Nothing is written unless every line belongs to exactly one order and the parts add back up
     * to the invoice, so a misread invoice cannot quietly become ten wrong files.
     */
    @Transactional
    public InvoiceSplitDTO generate(WorkOrder wo, String fullName, boolean regenerate) {
        FileStorage source = sourceInvoice(wo);
        List<FileStorage> existing = fileStorageRepository.findSplitsOf(source.getId());
        if (!existing.isEmpty() && !regenerate)
            throw new BadRequestException("Split invoices already exist for " + source.getOriginalFileName());

        try (PDDocument doc = PDDocument.load(new File(source.getFilePath()))) {
            InvoiceSplitEngine.Source s = InvoiceSplitEngine.parse(doc);
            List<InvoiceSplitEngine.Group> groups = InvoiceSplitEngine.groups(s);
            List<String> problems = new ArrayList<>(InvoiceSplitEngine.validate(s, groups));
            // A one-PO invoice is already "per PO": it goes out as it is, never as a lone -A copy.
            if (groups.size() < 2) problems.add(ONE_PO);
            if (!problems.isEmpty())
                throw new BadRequestException("Split not generated — " + String.join("; ", problems));

            if (!existing.isEmpty()) markDeleted(existing, fullName);

            Files.createDirectories(Paths.get(pdfUploadDir));
            // Files written so far, so a failure part-way leaves nothing behind: the database rolls
            // itself back, and these have to be taken back by hand to match.
            List<Path> written = new ArrayList<>();
            try {
                for (InvoiceSplitEngine.Group g : groups) {
                    byte[] pdf = InvoiceSplitEngine.render(s, g);
                    String original = splitFileName(source, s.invoiceNumber, g.suffix);
                    String stored = wo.getWoNumber() + "_split" + g.suffix + "_"
                            + System.currentTimeMillis() + ".pdf";
                    Path target = Paths.get(pdfUploadDir, stored);
                    Files.write(target, pdf);
                    written.add(target);

                    fileStorageRepository.save(FileStorage.builder()
                            .workOrder(wo)
                            .fileType(FileStorage.FileType.SPLIT)
                            .originalFileName(original)
                            .storedFileName(stored)
                            .filePath(target.toString())
                            .version(1)
                            .uploadedBy(fullName)
                            .parentFileId(source.getId())
                            .splitSuffix(g.suffix)
                            .splitPoNumber(g.po)
                            .splitAmount(round(g.total))
                            .splitGeneratedAt(LocalDateTime.now())
                            .build());
                }
                fileStorageRepository.flush();   // surface a database refusal while the files can still be undone
            } catch (Exception e) {
                for (Path p : written) {
                    try { Files.deleteIfExists(p); }
                    catch (Exception ignored) { log.warn("Left behind {} after a failed split", p); }
                }
                throw e;
            }
            log.info("DL {} invoice {} split into {} PO-wise invoices by {}",
                    wo.getWoNumber(), s.invoiceNumber, groups.size(), fullName);

        } catch (BadRequestException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Could not split invoice {}: {}", source.getFilePath(), e.toString());
            throw new BadRequestException("The split could not be generated — " + reason(e));
        }
        return preview(wo);
    }

    /** Removes the generated splits for a DL's invoice; the invoice itself is untouched. */
    @Transactional
    public int removeSplits(WorkOrder wo, String fullName) {
        List<FileStorage> splits = fileStorageRepository.findSplitsForWorkOrder(wo.getId());
        markDeleted(splits, fullName);
        return splits.size();
    }

    private void markDeleted(List<FileStorage> files, String fullName) {
        for (FileStorage f : files) {
            f.setDeleted(true);
            f.setDeletedAt(LocalDateTime.now());
            f.setRemarks("Replaced by a new split by " + fullName);
        }
        fileStorageRepository.saveAll(files);
    }

    // ── helpers ──────────────────────────────────────────────────────────

    /** The invoice to split: the DL's latest live invoice PDF. */
    private FileStorage sourceInvoice(WorkOrder wo) {
        return fileStorageRepository
                .findTopActiveByWorkOrderIdAndFileType(wo.getId(), FileStorage.FileType.PDF)
                .orElseThrow(() -> new ResourceNotFoundException(
                        "No invoice PDF is attached to " + wo.getWoNumber() + " yet"));
    }

    /**
     * Keeps the uploaded name and puts the suffix on the invoice number inside it, so
     * "INV 26182 TRILLIUM VALVES USA SEA.pdf" becomes "INV 26182-A TRILLIUM VALVES USA SEA.pdf".
     * The customer's name is never assumed — it simply stays where it already was.
     */
    static String splitFileName(FileStorage source, String invoiceNumber, String suffix) {
        return splitFileName(source.getOriginalFileName(), invoiceNumber, suffix);
    }

    static String splitFileName(String originalName, String invoiceNumber, String suffix) {
        String name = originalName == null ? "" : originalName;
        String base = name.toLowerCase().endsWith(".pdf") ? name.substring(0, name.length() - 4) : name;
        String marked = base.replaceFirst("(?<![A-Za-z0-9])" + java.util.regex.Pattern.quote(invoiceNumber)
                + "(?![A-Za-z0-9])", java.util.regex.Matcher.quoteReplacement(invoiceNumber + "-" + suffix));
        if (marked.equals(base)) marked = base + " " + invoiceNumber + "-" + suffix;  // number not in the name
        return marked + ".pdf";
    }

    private static Double round(double d) { return Math.round(d * 100.0) / 100.0; }

    private static String reason(Exception e) {
        String m = e.getMessage();
        return (m == null || m.isBlank()) ? e.getClass().getSimpleName() : m;
    }
}
