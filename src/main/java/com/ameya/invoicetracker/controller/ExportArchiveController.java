package com.ameya.invoicetracker.controller;

import com.ameya.invoicetracker.dto.ApiResponse;
import com.ameya.invoicetracker.dto.ArchiveSplitDTO;
import com.ameya.invoicetracker.service.ExportArchiveService;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * Splitting invoices that already live in the shared export archive, a month at a time, rather than
 * one dispatch list at a time.
 */
@RestController
@RequestMapping("/api/export-archive")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('INVOICE_CREATOR','GENERAL_MANAGER')")
public class ExportArchiveController {

    private final ExportArchiveService exportArchiveService;

    /** Financial years in the archive. */
    @GetMapping("/years")
    public ResponseEntity<ApiResponse<List<String>>> years() {
        return ResponseEntity.ok(ApiResponse.ok(exportArchiveService.years()));
    }

    /** Month folders within a year. */
    @GetMapping("/months")
    public ResponseEntity<ApiResponse<List<String>>> months(@RequestParam String year) {
        return ResponseEntity.ok(ApiResponse.ok(exportArchiveService.months(year)));
    }

    /** Every invoice in a month, with how many purchase orders it carries. */
    @GetMapping("/scan")
    public ResponseEntity<ApiResponse<ArchiveSplitDTO>> scan(@RequestParam String year,
                                                             @RequestParam String month) {
        return ResponseEntity.ok(ApiResponse.ok(exportArchiveService.scan(year, month)));
    }

    /** Splits the selected invoices and files them in the archive. */
    @PostMapping("/generate")
    public ResponseEntity<ApiResponse<ArchiveSplitDTO>> generate(@RequestBody GenerateRequest req) {
        ArchiveSplitDTO result = exportArchiveService.generate(
                req.getYear(), req.getMonth(), req.getFolders(), req.isOverwrite());
        long written = result.getInvoices().stream()
                .filter(i -> "WRITTEN".equals(i.getOutcome())).count();
        long files = result.getInvoices().stream().mapToInt(ArchiveSplitDTO.Invoice::getWritten).sum();
        return ResponseEntity.ok(ApiResponse.ok(
                written + " invoice(s) split into " + files + " files", result));
    }

    @Getter @Setter
    public static class GenerateRequest {
        private String year;
        private String month;
        private List<String> folders;
        private boolean overwrite;
    }
}
