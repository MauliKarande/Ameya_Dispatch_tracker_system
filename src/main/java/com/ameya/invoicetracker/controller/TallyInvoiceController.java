package com.ameya.invoicetracker.controller;

import com.ameya.invoicetracker.dto.*;
import com.ameya.invoicetracker.entity.FileStorage;
import com.ameya.invoicetracker.entity.WorkOrder;
import com.ameya.invoicetracker.exception.ResourceNotFoundException;
import com.ameya.invoicetracker.repository.FileStorageRepository;
import com.ameya.invoicetracker.repository.WorkOrderRepository;
import com.ameya.invoicetracker.service.ExcelParserService;
import com.ameya.invoicetracker.service.TallyCustomDataService;
import com.ameya.invoicetracker.service.TallyInvoiceService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.format.DateTimeFormatter;
import java.util.*;

@RestController
@RequestMapping("/api/tally")
@RequiredArgsConstructor
@Slf4j
public class TallyInvoiceController {

    private final WorkOrderRepository workOrderRepository;
    private final FileStorageRepository fileStorageRepository;
    private final TallyCustomDataService customData;
    private final ExcelParserService excelParser;
    private final TallyInvoiceService tallyService;

    /**
     * GET /api/tally/prefill/{workOrderId}
     * Returns all pre-filled data for the Create Invoice modal.
     */
    @GetMapping("/prefill/{workOrderId}")
    public ResponseEntity<ApiResponse<TallyPrefillDTO>> prefill(
            @PathVariable Long workOrderId,
            @RequestParam(defaultValue = "v374") String method) {
        WorkOrder wo = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> new ResourceNotFoundException("WorkOrder not found: " + workOrderId));

        TallyPrefillDTO dto = new TallyPrefillDTO();

        // --- Party matching ---
        String customerName = wo.getCustomerName();
        String[] partyMatch = customData.matchParty(customerName);
        String tallyName = partyMatch != null ? partyMatch[0] : customerName;
        String currency  = partyMatch != null ? partyMatch[1] : "DOLLAR";
        String country   = partyMatch != null && partyMatch.length > 2 ? partyMatch[2] : "";

        dto.setPartyTally(tallyName);
        dto.setCurrency(currency);
        dto.setPartyCountry(country);
        dto.setPartyKnown(partyMatch != null);

        // --- Shipment mode mapping ---
        String mode = resolveMode(wo.getShipmentMode());
        dto.setAirSea(mode);

        // --- Export details ---
        Map<String, String> exp = customData.getExportDetails(tallyName, mode);
        if (exp != null) {
            dto.setTerms(exp.getOrDefault("terms", ""));
            dto.setPortLoading(exp.getOrDefault("port_loading", ""));
            dto.setPortDischarge(exp.getOrDefault("port_discharge", ""));
            dto.setFinalDest(exp.getOrDefault("final_dest", ""));
            dto.setCountryDest(exp.getOrDefault("country_dest", ""));
            dto.setBuyerName(exp.getOrDefault("buyer_name", ""));
            dto.setBuyerAddress(exp.getOrDefault("buyer_address", ""));
        }
        // Dual address override
        Map<String, String> dual = customData.getDualAddress(tallyName);
        if (dual != null) {
            if (!dual.getOrDefault("buyer_name", "").isBlank())
                dto.setBuyerName(dual.get("buyer_name"));
            if (!dual.getOrDefault("buyer_address", "").isBlank())
                dto.setBuyerAddress(dual.get("buyer_address"));
        }

        // --- Address ---
        Map<String, Object> addr = customData.getAddress(tallyName);
        @SuppressWarnings("unchecked")
        List<String> savedLines = addr != null ? (List<String>) addr.getOrDefault("address_lines", List.of()) : List.of();
        if (addr != null && !savedLines.isEmpty()) {
            dto.setMailingName((String) addr.getOrDefault("mailing_name", tallyName));
            dto.setAddressLines(savedLines);
        } else {
            // No saved address on file — try fetching it live from Tally's own ledger master
            // (long-standing customers often have it there even though it was never re-entered
            // into ameya_custom_data.json), and cache it for next time.
            Map<String, Object> live = tallyService.fetchLedgerAddressFromTally(tallyName, null);
            @SuppressWarnings("unchecked")
            List<String> liveLines = live != null ? (List<String>) live.get("address_lines") : null;
            if (liveLines != null && !liveLines.isEmpty()) {
                String liveMailingName = (String) live.getOrDefault("mailing_name", tallyName);
                dto.setMailingName(liveMailingName);
                dto.setAddressLines(liveLines);
                customData.cacheAddress(tallyName, liveMailingName, liveLines, (String) live.getOrDefault("country", ""));
            } else {
                dto.setMailingName(tallyName);
                dto.setAddressLines(List.of());
            }
        }

        // --- Voucher number ---
        String last = customData.getLastVoucherNo();
        dto.setLastVoucherNo(last);
        dto.setNextVoucherNo(customData.incrementVoucherNo(last));

        // --- Invoice folder ---
        dto.setMainInvoiceFolder(customData.getMainInvoiceFolder());

        // --- Parse latest Excel ---
        Optional<FileStorage> xlsOpt = fileStorageRepository
                .findTopActiveByWorkOrderIdAndFileType(workOrderId, FileStorage.FileType.EXCEL);
        if (xlsOpt.isPresent()) {
            FileStorage fs = xlsOpt.get();
            dto.setExcelFileId(fs.getId());
            log.info("Parsing Excel: {}", fs.getFilePath());
            List<TallyPartDTO> parts = excelParser.parseParts(fs.getFilePath(), customerName, method);
            dto.setParts(parts);
            if (parts.isEmpty()) {
                dto.setParseError("No parts could be extracted from: " + fs.getOriginalFileName()
                        + ". Check if the customer name in Excel matches the work order.");
            }
        } else {
            dto.setParts(List.of());
            dto.setParseError("No Excel file uploaded for this dispatch.");
        }

        return ResponseEntity.ok(ApiResponse.ok(dto));
    }

    /**
     * POST /api/tally/send
     * Builds Tally XML and sends it to Tally HTTP API.
     */
    @PostMapping("/send")
    public ResponseEntity<ApiResponse<Map<String, String>>> send(@RequestBody TallyCreateRequest req) {
        if (req.getParts() == null || req.getParts().isEmpty()) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.error("No parts in request"));
        }
        // A repeated invoice number is worth saying out loud, but it is not always a mistake: a
        // voucher deleted in Tally leaves its number free to use again. So this warns and sends.
        String clash = invoiceNumberClash(req.getVoucherNumber(), req.getWorkOrderId());
        if (clash != null) log.info("Sending invoice {} though {}", req.getVoucherNumber(), clash);

        // Every part is matched to its open line on the customer's Sales Order in Tally first, so
        // the invoice goes in against the order (as Accounts' hand-made invoices do).
        List<String> orderLinks = tallyService.linkSalesOrders(req);
        long linkedCount = orderLinks.stream().filter(s -> s.startsWith("Linked:")).count();
        log.info("Invoice {}: {} of {} parts linked to Sales Orders", req.getVoucherNumber(), linkedCount, req.getParts().size());

        String tallyResponse = tallyService.sendToTally(req);
        String status;
        if (tallyResponse.contains("<CREATED>1</CREATED>")) status = "CREATED";
        else if (tallyResponse.contains("<ALTERED>1</ALTERED>")) status = "ALTERED";
        else if (tallyResponse.startsWith("ERROR:")) status = "CONNECTION_ERROR";
        else if (tallyResponse.contains("LINEERROR")) status = "LINE_ERROR";
        // Tally rejected the voucher without saying why (e.g. totals not balancing); see tally.imp.
        else if (tallyResponse.matches("(?s).*<EXCEPTIONS>[1-9]\\d*</EXCEPTIONS>.*")) status = "TALLY_EXCEPTION";
        else status = "UNKNOWN";

        if (("CREATED".equals(status) || "ALTERED".equals(status)) && req.getWorkOrderId() != null) {
            try {
                TallyInvoiceService.InvoiceTotals totals = tallyService.computeTotals(req);
                workOrderRepository.findById(req.getWorkOrderId()).ifPresent(wo -> {
                    wo.setInvoiceCurrency(totals.currency());
                    wo.setCurrencyExchangeRate(totals.exchangeRate());
                    wo.setInvoiceValueInCurrency(totals.totalForeign());
                    wo.setInvoiceValueInINR(totals.totalInr());
                    workOrderRepository.save(wo);
                });
            } catch (Exception e) {
                log.warn("Could not persist invoice currency/rate for workOrderId={}: {}",
                        req.getWorkOrderId(), e.getMessage());
            }
        }

        Map<String, String> result = new HashMap<>();
        result.put("status", status);
        if (clash != null) result.put("warning", clash);
        result.put("orderLinkSummary", linkedCount + " of " + req.getParts().size() + " parts linked to Sales Orders in Tally");
        result.put("orderLinks", String.join("\n", orderLinks));
        result.put("tallyResponse", tallyResponse.length() > 1000
                ? tallyResponse.substring(0, 1000) : tallyResponse);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * POST /api/tally/create-folders
     * Creates invoice folder + 3 blank PDF files.
     */
    @PostMapping("/create-folders")
    public ResponseEntity<ApiResponse<Map<String, String>>> createFolders(@RequestBody TallyCreateRequest req) {
        String folder = req.getMainInvoiceFolder();
        if (folder == null || folder.isBlank()) {
            folder = customData.getMainInvoiceFolder();
        }
        if (folder.isBlank()) {
            return ResponseEntity.badRequest()
                    .body(ApiResponse.error("Main invoice folder path not configured"));
        }
        boolean multiBox = req.getWorkOrderId() != null && workOrderRepository.findById(req.getWorkOrderId())
                .map(wo -> "MORE_THAN_ONE_BOX".equals(wo.getPackingType()))
                .orElse(false);
        String folderParty = customData.folderPartyName(req.getPartyTally());
        String result = tallyService.createFolders(
                req.getVoucherNumber(), folderParty != null ? folderParty : req.getPartyTally(),
                req.getAirSea(), folder, multiBox, folderParty != null);

        Map<String, String> resp = new HashMap<>();
        if (result.startsWith("OK:")) {
            resp.put("status", "OK");
            resp.put("folderPath", result.substring(3));
        } else {
            resp.put("status", "ERROR");
            resp.put("message", result);
        }
        return ResponseEntity.ok(ApiResponse.ok(resp));
    }

    /**
     * POST /api/tally/check-parts
     * Queries Tally HTTP server for all stock items and returns which parts exist.
     */
    @PostMapping("/check-parts")
    public ResponseEntity<ApiResponse<Map<String, Object>>> checkParts(@RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        List<String> parts = (List<String>) body.get("parts");
        if (parts == null || parts.isEmpty()) {
            return ResponseEntity.badRequest().body(ApiResponse.error("No parts provided"));
        }
        String tallyServer = (String) body.get("tallyServer");
        try {
            Map<String, Object> result = tallyService.checkPartsInTally(parts, tallyServer);
            return ResponseEntity.ok(ApiResponse.ok(result));
        } catch (Exception e) {
            return ResponseEntity.status(503).body(ApiResponse.error(e.getMessage()));
        }
    }

    /**
     * POST /api/tally/save-party
     * Saves current party + export details back to ameya_custom_data.json.
     */
    @PostMapping("/save-party")
    public ResponseEntity<ApiResponse<String>> saveParty(@RequestBody TallyCreateRequest req) {
        try {
            customData.savePartyDetails(
                    customerNameOf(req.getWorkOrderId()),
                    req.getPartyTally(),
                    req.getCurrency(),
                    req.getPartyCountry(),
                    req.getAirSea() != null ? req.getAirSea() : "AIR",
                    req.getTerms(),
                    req.getPortLoading(),
                    req.getPortDischarge(),
                    req.getFinalDest(),
                    req.getCountryDest(),
                    req.getBuyerName(),
                    req.getBuyerAddress());
            return ResponseEntity.ok(ApiResponse.ok("Party details saved to ameya_custom_data.json"));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    /**
     * POST /api/tally/create-party
     * Creates a new party in ameya_custom_data.json: exact Tally name, currency,
     * country, and mailing address lines. Export details (AIR/SEA terms & ports)
     * are saved separately via the existing /save-party flow.
     */
    @PostMapping("/create-party")
    public ResponseEntity<ApiResponse<String>> createParty(@RequestBody Map<String, Object> body) {
        try {
            @SuppressWarnings("unchecked")
            List<String> addressLines = (List<String>) body.getOrDefault("addressLines", List.of());
            Long woId = body.get("workOrderId") instanceof Number n ? n.longValue() : null;
            customData.createParty(
                    customerNameOf(woId),
                    (String) body.get("partyName"),
                    (String) body.get("currency"),
                    (String) body.get("country"),
                    (String) body.get("mailingName"),
                    addressLines);
            return ResponseEntity.ok(ApiResponse.ok("Party created"));
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(ApiResponse.error(e.getMessage()));
        }
    }

    /**
     * The DL's own customer name, which is what a saved party is keyed by so the next DL
     * for the same customer resolves straight away. Null when the DL can't be resolved —
     * the party then falls back to being keyed by its Tally name.
     */
    private String customerNameOf(Long workOrderId) {
        if (workOrderId == null) return null;
        return workOrderRepository.findById(workOrderId).map(WorkOrder::getCustomerName).orElse(null);
    }

    /**
     * GET /api/tally/export-details?party=...&mode=...
     * Returns saved export details (terms, ports, etc.) for a party+mode combination.
     */
    @GetMapping("/export-details")
    public ResponseEntity<ApiResponse<Map<String, String>>> exportDetails(
            @RequestParam String party,
            @RequestParam String mode) {
        Map<String, String> details = customData.getExportDetails(party, mode);
        return ResponseEntity.ok(ApiResponse.ok(details != null ? details : new HashMap<>()));
    }

    /**
     * GET /api/tally/ping
     * Checks if the Tally HTTP server is reachable (optionally at a caller-supplied address).
     */
    @GetMapping("/ping")
    public ResponseEntity<ApiResponse<Map<String, String>>> ping(
            @RequestParam(required = false) String tallyServer) {
        Map<String, String> result = tallyService.pingTally(tallyServer);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * GET /api/tally/client-ip
     * Returns the caller's LAN IP address, as seen by this server. Used by the
     * frontend's "This Machine" option so a user's own PC can be picked as the
     * Tally server without typing its IP manually.
     */
    @GetMapping("/client-ip")
    public ResponseEntity<ApiResponse<Map<String, String>>> clientIp(HttpServletRequest request) {
        String ip = request.getHeader("X-Forwarded-For");
        if (ip != null && !ip.isBlank()) {
            ip = ip.split(",")[0].strip();
        } else {
            ip = request.getRemoteAddr();
        }
        Map<String, String> result = new HashMap<>();
        result.put("ip", ip);
        return ResponseEntity.ok(ApiResponse.ok(result));
    }

    /**
     * POST /api/tally/reload-custom-data
     * Reloads ameya_custom_data.json from disk.
     */
    @PostMapping("/reload-custom-data")
    public ResponseEntity<ApiResponse<String>> reloadCustomData() {
        customData.reload();
        return ResponseEntity.ok(ApiResponse.ok("Custom data reloaded"));
    }

    // ── Helpers ──────────────────────────────────────────────────────────
    private String resolveMode(String shipmentMode) {
        if (shipmentMode == null) return "AIR";
        String m = shipmentMode.toUpperCase();
        if (m.contains("SEA") || m.contains("OCEAN") || m.contains("FCL") || m.contains("LCL")) return "SEA";
        return "AIR";
    }

    /** The dispatch already using this invoice number, if any, as a message fit to show. */
    private String invoiceNumberClash(String invoiceNumber, Long workOrderId) {
        if (invoiceNumber == null || invoiceNumber.isBlank()) return null;
        String wanted = invoiceNumber.trim();
        for (com.ameya.invoicetracker.entity.WorkOrder other
                : workOrderRepository.findByInvoiceNumberIgnoreCase(wanted)) {
            if (workOrderId != null && workOrderId.equals(other.getId())) continue;
            return "Invoice number " + wanted + " is already used by " + other.getWoNumber()
                 + " (" + other.getCustomerName() + ")";
        }
        return null;
    }
}
