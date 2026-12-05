package com.ameya.invoicetracker.controller;

import com.ameya.invoicetracker.dto.ApiResponse;
import com.ameya.invoicetracker.service.GraphMailClient;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.util.HtmlUtils;

import java.net.InetAddress;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Lets scripts on this server (the DVR monitor) mail IT through the tracker's connected Outlook
 * mailbox. Open without login, so it only answers calls from this machine that carry the key
 * set in app.it-alert.key.
 */
@Slf4j
@RestController
@RequestMapping("/api/internal")
@RequiredArgsConstructor
public class ItAlertController {

    private final GraphMailClient graph;

    @Value("${app.it-alert.key:}")
    private String key;

    @Value("${app.it-alert.to:it@ameyaengineers.com}")
    private String to;

    @PostMapping("/it-alert")
    public ResponseEntity<ApiResponse<Void>> alert(@RequestBody Map<String, String> body,
                                                   @RequestHeader(value = "X-Alert-Key", required = false) String given,
                                                   HttpServletRequest req) {
        if (!fromThisMachine(req.getRemoteAddr()) || key.isBlank() || given == null
                || !MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8)))
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(ApiResponse.error("Not allowed"));

        String subject = body.getOrDefault("subject", "IT alert");
        String text = body.getOrDefault("text", "");
        String html = "<div style=\"font-family:Segoe UI,Arial,sans-serif;font-size:14px\"><pre style=\"font-family:inherit;white-space:pre-wrap\">"
                + HtmlUtils.htmlEscape(text) + "</pre></div>";
        List<String> recipients = Arrays.stream(to.split("[,;]")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        graph.sendSimple(recipients, subject, html, "IT alert");
        log.info("IT alert mailed to {}: {}", recipients, subject);
        return ResponseEntity.ok(ApiResponse.ok(null));
    }

    private static boolean fromThisMachine(String addr) {
        try {
            InetAddress a = InetAddress.getByName(addr);
            return a.isLoopbackAddress() || java.net.NetworkInterface.getByInetAddress(a) != null;
        } catch (Exception e) {
            return false;
        }
    }
}
