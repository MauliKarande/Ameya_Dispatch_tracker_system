package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.InvoiceCheckDTO;
import com.ameya.invoicetracker.entity.FileStorage;
import com.ameya.invoicetracker.entity.WorkOrder;
import com.ameya.invoicetracker.repository.FileStorageRepository;
import com.ameya.invoicetracker.repository.WorkOrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * Re-runs the invoice checklist over invoice PDFs already uploaded, so stored results are
 * rebuilt after the checks themselves change.
 *
 * Off unless explicitly switched on, and it exits once finished, so it never affects a
 * normal start. Run it on a spare port so the live instance keeps serving:
 *
 *   java -jar invoice-tracker-1.0.0.jar --server.port=0 \
 *        --app.recheck-invoices=true --app.recheck-from=2026-08-01 --app.recheck-to=2026-08-31
 */
@Component
@ConditionalOnProperty(name = "app.recheck-invoices", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class InvoiceRecheckRunner implements ApplicationRunner {

    private final WorkOrderRepository workOrderRepository;
    private final FileStorageRepository fileStorageRepository;
    private final InvoiceCheckService invoiceCheckService;
    private final org.springframework.context.ConfigurableApplicationContext context;

    @Value("${app.recheck-from:}") private String fromDate;
    @Value("${app.recheck-to:}")   private String toDate;

    @Override
    public void run(ApplicationArguments args) {
        LocalDateTime from = fromDate.isBlank() ? LocalDateTime.of(1970, 1, 1, 0, 0)
                                                : LocalDate.parse(fromDate).atStartOfDay();
        LocalDateTime to   = toDate.isBlank()   ? LocalDateTime.now()
                                                : LocalDate.parse(toDate).plusDays(1).atStartOfDay();

        log.info("=== Invoice re-check starting for PDFs uploaded {} .. {} ===", from, to);
        int seen = 0, rechecked = 0, skipped = 0, failedChecks = 0, passedChecks = 0;

        List<WorkOrder> all = workOrderRepository.findAll();
        for (WorkOrder wo : all) {
            Optional<FileStorage> pdf = fileStorageRepository
                    .findTopByWorkOrderIdAndFileTypeOrderByVersionDesc(wo.getId(), FileStorage.FileType.PDF);
            if (pdf.isEmpty()) continue;
            FileStorage fs = pdf.get();
            if (fs.isDeleted()) continue;
            if (fs.getUploadedAt() == null || fs.getUploadedAt().isBefore(from) || !fs.getUploadedAt().isBefore(to)) continue;

            seen++;
            try {
                byte[] bytes = Files.readAllBytes(Paths.get(fs.getFilePath()));
                InvoiceCheckDTO result = invoiceCheckService.checkAndRecord(wo, bytes, fs.getId());
                if (!result.isApplicable()) { skipped++; continue; }
                rechecked++;
                if (result.isAllPassed()) passedChecks++; else failedChecks++;
                log.info("  {} inv {} -> {}", wo.getWoNumber(), result.getInvoiceNumberInPdf(),
                        result.isAllPassed() ? "all passed"
                                             : result.getFailedCount() + " failed of "
                                               + (result.getPassedCount() + result.getFailedCount()));
            } catch (Exception e) {
                skipped++;
                log.warn("  {} could not be re-checked: {}", wo.getWoNumber(), e.getMessage());
            }
        }

        log.info("=== Invoice re-check finished: {} invoices in range, {} re-checked "
               + "({} all-passed, {} with failures), {} skipped ===",
                 seen, rechecked, passedChecks, failedChecks, skipped);

        // This is a one-shot maintenance run, not a server — shut down once done
        System.exit(org.springframework.boot.SpringApplication.exit(context, () -> 0));
    }
}
