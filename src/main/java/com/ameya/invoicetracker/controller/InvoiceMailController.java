package com.ameya.invoicetracker.controller;

import com.ameya.invoicetracker.dto.ApiResponse;
import com.ameya.invoicetracker.dto.InvoiceMailDTO;
import com.ameya.invoicetracker.service.GraphMailClient;
import com.ameya.invoicetracker.service.InvoiceMailDeliveryService;
import com.ameya.invoicetracker.service.InvoiceMailScheduleService;
import com.ameya.invoicetracker.service.InvoiceMailService;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/** The accountant's Send Invoice Mail page. */
@RestController
@RequestMapping("/api/invoice-mail")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ACCOUNTANT')")
public class InvoiceMailController {

    private final InvoiceMailService mailService;
    private final GraphMailClient graph;
    private final InvoiceMailScheduleService scheduleService;
    private final InvoiceMailDeliveryService deliveryService;

    @GetMapping("/queue")
    public ResponseEntity<ApiResponse<List<InvoiceMailDTO.Row>>> queue(
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        LocalDate end = to != null ? to : LocalDate.now();
        LocalDate start = from != null ? from : end.minusDays(30);
        return ResponseEntity.ok(ApiResponse.ok(mailService.queue(start, end)));
    }

    @GetMapping("/{workOrderId}/preview")
    public ResponseEntity<ApiResponse<InvoiceMailDTO.Preview>> preview(@PathVariable Long workOrderId) {
        return ResponseEntity.ok(ApiResponse.ok(mailService.preview(workOrderId)));
    }

    @PostMapping("/{workOrderId}/send")
    public ResponseEntity<ApiResponse<InvoiceMailDTO.Result>> send(
            @PathVariable Long workOrderId, @RequestBody InvoiceMailDTO.SendRequest req,
            @AuthenticationPrincipal UserDetails ud) {
        InvoiceMailDTO.Result r = mailService.send(workOrderId, req, ud.getUsername());
        return ResponseEntity.ok(ApiResponse.ok(r.getMessage(), r));
    }

    @PostMapping("/send-bulk")
    public ResponseEntity<ApiResponse<List<InvoiceMailDTO.Result>>> sendBulk(
            @RequestBody InvoiceMailDTO.BulkRequest req, @AuthenticationPrincipal UserDetails ud) {
        return ResponseEntity.ok(ApiResponse.ok(mailService.sendDefaults(
                req.getWorkOrderIds() == null ? List.of() : req.getWorkOrderIds(), ud.getUsername())));
    }

    @GetMapping("/log")
    public ResponseEntity<ApiResponse<List<InvoiceMailDTO.Log>>> log() {
        return ResponseEntity.ok(ApiResponse.ok(mailService.recentLog()));
    }

    // ── scheduled batches ────────────────────────────────────────────────

    @GetMapping("/schedules")
    public ResponseEntity<ApiResponse<List<InvoiceMailDTO.Schedule>>> schedules() {
        return ResponseEntity.ok(ApiResponse.ok(scheduleService.list()));
    }

    @PostMapping("/schedules")
    public ResponseEntity<ApiResponse<InvoiceMailDTO.Schedule>> schedule(
            @RequestBody InvoiceMailDTO.ScheduleRequest req, @AuthenticationPrincipal UserDetails ud) {
        return ResponseEntity.ok(ApiResponse.ok("Scheduled", scheduleService.create(req, ud.getUsername())));
    }

    @DeleteMapping("/schedules/{id}")
    public ResponseEntity<ApiResponse<Void>> cancelSchedule(@PathVariable Long id) {
        scheduleService.cancel(id);
        return ResponseEntity.ok(ApiResponse.ok("Schedule cancelled", null));
    }

    // ── customer contacts ────────────────────────────────────────────────

    @GetMapping("/contacts")
    public ResponseEntity<ApiResponse<List<InvoiceMailDTO.Contact>>> contacts() {
        return ResponseEntity.ok(ApiResponse.ok(mailService.contacts()));
    }

    @PutMapping("/contacts")
    public ResponseEntity<ApiResponse<InvoiceMailDTO.Contact>> saveContact(
            @RequestBody InvoiceMailDTO.Contact contact, @AuthenticationPrincipal UserDetails ud) {
        return ResponseEntity.ok(ApiResponse.ok("Saved", mailService.saveContact(contact, ud.getUsername())));
    }

    // ── template ─────────────────────────────────────────────────────────

    @GetMapping("/contacts/history")
    public ResponseEntity<ApiResponse<List<InvoiceMailDTO.ContactChange>>> contactHistory(@RequestParam String customer) {
        return ResponseEntity.ok(ApiResponse.ok(mailService.contactHistory(customer)));
    }

    /** Reads delivery reports now instead of waiting for the next three-minute check. */
    @PostMapping("/delivery/check")
    public ResponseEntity<ApiResponse<Integer>> checkDelivery() {
        return ResponseEntity.ok(ApiResponse.ok(deliveryService.check()));
    }

    @GetMapping("/template")
    public ResponseEntity<ApiResponse<InvoiceMailDTO.Template>> template() {
        return ResponseEntity.ok(ApiResponse.ok(mailService.template()));
    }

    @PutMapping("/template")
    public ResponseEntity<ApiResponse<InvoiceMailDTO.Template>> saveTemplate(
            @RequestBody InvoiceMailDTO.Template t, @AuthenticationPrincipal UserDetails ud) {
        return ResponseEntity.ok(ApiResponse.ok("Template saved", mailService.saveTemplate(t, ud.getUsername())));
    }

    // ── mailbox connection ───────────────────────────────────────────────

    @GetMapping("/mailbox")
    public ResponseEntity<ApiResponse<Map<String, Object>>> mailbox() {
        return ResponseEntity.ok(ApiResponse.ok(graph.status()));
    }

    @PutMapping("/mailbox/config")
    public ResponseEntity<ApiResponse<Map<String, Object>>> saveConfig(
            @RequestBody Map<String, String> body, @AuthenticationPrincipal UserDetails ud) {
        return ResponseEntity.ok(ApiResponse.ok("Outlook settings saved",
                graph.saveConfig(body.get("tenantId"), body.get("clientId"), ud.getUsername())));
    }

    @PostMapping("/mailbox/connect")
    public ResponseEntity<ApiResponse<Map<String, Object>>> connect() {
        return ResponseEntity.ok(ApiResponse.ok(graph.startDeviceLogin()));
    }

    @PostMapping("/mailbox/connect/poll")
    public ResponseEntity<ApiResponse<Map<String, Object>>> poll(@AuthenticationPrincipal UserDetails ud) {
        return ResponseEntity.ok(ApiResponse.ok(graph.pollDeviceLogin(ud.getUsername())));
    }

    @DeleteMapping("/mailbox")
    public ResponseEntity<ApiResponse<Void>> disconnect(@AuthenticationPrincipal UserDetails ud) {
        graph.disconnect(ud.getUsername());
        return ResponseEntity.ok(ApiResponse.ok("Mailbox disconnected", null));
    }
}
