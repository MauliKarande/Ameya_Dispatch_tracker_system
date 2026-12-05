package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.InvoiceSplitDTO;
import com.ameya.invoicetracker.entity.WorkOrder;
import com.ameya.invoicetracker.repository.WorkOrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

/**
 * Exercises the split of one DL's invoice from a real application context, so the wiring, the
 * stored file paths and the reconciliation can be checked without a browser session.
 *
 * Off unless switched on, and it exits when finished:
 *
 *   java -jar invoice-tracker-1.0.0.jar --server.port=0 \
 *        --app.split-check=DL-2026-0170 [--app.split-generate=true]
 */
@Component
@ConditionalOnProperty(name = "app.split-check")
@RequiredArgsConstructor
@Slf4j
public class InvoiceSplitCheckRunner implements ApplicationRunner {

    private final WorkOrderRepository workOrderRepository;
    private final InvoiceSplitService invoiceSplitService;
    private final ConfigurableApplicationContext context;

    @Value("${app.split-check}") private String woNumber;
    @Value("${app.split-generate:false}") private boolean generate;

    @Override
    public void run(ApplicationArguments args) {
        int exit = 0;
        try {
            WorkOrder wo = workOrderRepository.findByWoNumber(woNumber)
                    .orElseThrow(() -> new IllegalStateException("No such DL: " + woNumber));

            InvoiceSplitDTO p = invoiceSplitService.preview(wo);
            log.info("=== {} — invoice {} ({}), {} of {} pages are commercial ===",
                    woNumber, p.getInvoiceNumber(), p.getCurrency(),
                    p.getCommercialPages(), p.getTotalPagesInFile());
            log.info("    {} items across {} purchase orders", p.getItemCount(), p.getParts().size());
            for (InvoiceSplitDTO.Part part : p.getParts())
                log.info("    {} -> PO {} | {} item(s) | qty {} | {} | {}",
                        part.getSuffix(), part.getPoNumber(), part.getItemCount(),
                        part.getQty(), part.getAmount(), part.getFileName());
            log.info("    splits {} vs invoice {} — difference {}",
                    p.getSplitTotal(), p.getInvoiceTotal(), p.getDifference());
            log.info("    can generate: {}   already exists: {}", p.isCanGenerate(), p.isAlreadyExists());
            p.getProblems().forEach(x -> log.warn("    PROBLEM: {}", x));
            if (!p.isCanGenerate()) exit = 1;

            if (generate && p.isCanGenerate()) {
                InvoiceSplitDTO done = invoiceSplitService.generate(wo, "split check", p.isAlreadyExists());
                log.info("=== generated {} files ===", done.getParts().size());
                for (InvoiceSplitDTO.Part part : done.getParts())
                    log.info("    {} -> file #{} {}", part.getSuffix(), part.getFileId(), part.getFileName());
            }
        } catch (Exception e) {
            log.error("Split check failed: {}", e.toString());
            exit = 2;
        }
        System.exit(SpringApplication.exit(context, () -> 0) == 0 ? exit : 3);
    }
}
