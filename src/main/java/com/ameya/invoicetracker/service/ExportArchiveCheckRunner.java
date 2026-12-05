package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.ArchiveSplitDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * Exercises the Split Archive scan, and optionally one generate, from a real application context —
 * so the share can be checked under the account the service actually runs as.
 *
 *   java -jar invoice-tracker-1.0.0.jar --server.port=0 \
 *        --app.archive-check=2026-27 --app.archive-month="6 SEPT" [--app.archive-generate=FOLDER]
 */
@Component
@ConditionalOnProperty(name = "app.archive-check")
@RequiredArgsConstructor
@Slf4j
public class ExportArchiveCheckRunner implements ApplicationRunner {

    private final ExportArchiveService archive;
    private final ConfigurableApplicationContext context;

    @Value("${app.archive-check}")          private String year;
    @Value("${app.archive-month}")          private String month;
    @Value("${app.archive-generate:}")      private String generateFolder;

    @Override
    public void run(ApplicationArguments args) {
        int exit = 0;
        try {
            ArchiveSplitDTO scan = archive.scan(year, month);
            log.info("=== {} / {} — {} invoice folders ===", year, month, scan.getInvoices().size());
            log.info("    root            : {}", scan.getRoot());
            log.info("    can write here  : {}", scan.isCanWriteToArchive());
            if (scan.getStagingDir() != null) log.info("    staging instead : {}", scan.getStagingDir());

            long multi = scan.getInvoices().stream().filter(i -> i.getPoCount() > 1).count();
            long ready = scan.getInvoices().stream().filter(ArchiveSplitDTO.Invoice::isNeedsSplit).count();
            long bad   = scan.getInvoices().stream().filter(i -> i.getProblem() != null).count();
            log.info("    more than 1 PO  : {}", multi);
            log.info("    ready to split  : {}", ready);
            log.info("    unreadable      : {}", bad);
            scan.getInvoices().stream().filter(i -> i.getProblem() != null)
                .forEach(i -> log.warn("    ! {} — {}", i.getFolder(), i.getProblem()));

            if (!generateFolder.isBlank()) {
                List<String> folders = Arrays.asList(generateFolder.split("\\|"));
                ArchiveSplitDTO res = archive.generate(year, month, folders, true);
                for (ArchiveSplitDTO.Invoice i : res.getInvoices())
                    log.info("    {} {} -> {} file(s) {}", i.getOutcome(), i.getFolder(),
                            i.getWritten(), i.getProblem() == null ? "" : "(" + i.getProblem() + ")");
            }
        } catch (Exception e) {
            log.error("Archive check failed: {}", e.toString());
            exit = 2;
        }
        System.exit(SpringApplication.exit(context, () -> 0) == 0 ? exit : 3);
    }
}
