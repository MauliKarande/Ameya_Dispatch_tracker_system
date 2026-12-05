package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.entity.AppSetting;
import com.ameya.invoicetracker.entity.InvoiceMailLog;
import com.ameya.invoicetracker.repository.AppSettingRepository;
import com.ameya.invoicetracker.repository.InvoiceMailLogRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Works out whether each invoice mail reached the customer.
 *
 * Every mail asks for a delivery receipt, so the accounts inbox receives one of:
 *  - "Delivered: subject"  — the customer's server confirmed delivery;
 *  - "Relayed: subject"    — it left Microsoft 365 fine, but the customer's server does not confirm;
 *  - "Delivery delayed: …" — still being retried;
 *  - "Undeliverable: …"    — bounced, with the reason.
 * Every few minutes these reports are read, matched back to the mail by its Message-ID (or failing
 * that its subject, which is the invoice file name), and the result stored per recipient.
 * Confirmations are then filed in the "Invoice delivery reports" folder so they do not fill the
 * inbox; bounces stay in the inbox where the accountant will see them. Reports for mails the
 * tracker did not send are never touched.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InvoiceMailDeliveryService {

    static final String KEY_WATERMARK = "mail.delivery.watermark";

    /** How long after sending a report is still matched to the mail. */
    private static final Duration TRACK_WINDOW = Duration.ofDays(30);

    private static final Pattern PREFIX = Pattern.compile(
            "^(?:(?:undeliverable|delivered|relayed|delivery delayed|delayed|not delivered|"
            + "delivery status notification \\([^)]*\\)|failure notice|returned mail)\\s*:?\\s*)+",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MESSAGE_ID = Pattern.compile("<[^<>\\s]+@[^<>\\s]+>");
    private static final Pattern REMOTE = Pattern.compile("(?i)remote server returned '([^']+)'");
    private static final Pattern SMTP_CODE = Pattern.compile("\\b[45]\\d\\d[ -][45]\\.\\d{1,3}\\.\\d{1,3}\\b.*");
    /** A bounce that blames a whole domain, e.g. "DNS domain example.com does not exist". */
    private static final Pattern BAD_DOMAIN = Pattern.compile("(?i)\\bdomain\\s+([a-z0-9-]+(?:\\.[a-z0-9-]+)*\\.[a-z]{2,})\\b");
    /** Where a report starts quoting the original mail, whose To/CC lines name every recipient. */
    private static final Pattern ORIGINAL = Pattern.compile("(?i)original message headers|^-+\\s*original message\\s*-+$|^received: from",
            Pattern.MULTILINE);

    static final Map<String, Integer> RANK = Map.of("DELAYED", 1, "RELAYED", 2, "DELIVERED", 3, "BOUNCED", 4);

    private final GraphMailClient graph;
    private final InvoiceMailLogRepository logRepository;
    private final AppSettingRepository settings;
    private final ObjectMapper mapper = new ObjectMapper();

    /** One recipient's delivery state. */
    public record Recipient(String status, String detail, String at) {}

    @Scheduled(fixedDelay = 180_000, initialDelay = 90_000)
    public void poll() {
        if (!graph.configured() || graph.connectedAccount() == null || !graph.canReadMailbox()) return;
        try {
            check();
        } catch (Exception e) {
            log.warn("Invoice mail: delivery report check failed: {}", e.getMessage());
        }
    }

    /** Reads new reports and updates the mails they belong to. Returns how many mails changed. */
    public synchronized int check() {
        List<InvoiceMailLog> tracked = logRepository.findTrackedSince(LocalDateTime.now().minus(TRACK_WINDOW));
        if (tracked.isEmpty()) {
            saveWatermark(Instant.now().minus(Duration.ofMinutes(5)));
            return 0;
        }
        Instant since = watermark(tracked);
        List<GraphMailClient.InboxMessage> inbox = graph.inboxSince(since, 500);

        Set<InvoiceMailLog> changed = new LinkedHashSet<>();
        Instant newest = since;
        for (GraphMailClient.InboxMessage m : inbox) {
            if (m.received().isAfter(newest)) newest = m.received();
            String kind = kind(m);
            if (kind == null) continue;
            InvoiceMailLog mail = match(m, tracked);
            if (mail == null) continue;
            // A monthly mail carries several DLs' invoices and is logged once per DL.
            for (InvoiceMailLog l : sameMail(mail, tracked))
                if (apply(l, m, kind)) changed.add(l);
            if (kind.equals("DELIVERED") || kind.equals("RELAYED")) graph.moveToReportFolder(m.id());
        }
        logRepository.saveAll(changed);
        // Bounces stay in the inbox and are seen again; a short overlap is harmless since applying
        // the same report twice changes nothing.
        saveWatermark(newest.minus(Duration.ofMinutes(2)));
        if (!changed.isEmpty()) log.info("Invoice mail: delivery status updated for {} mail(s)", changed.size());
        return changed.size();
    }

    // ── classifying ──────────────────────────────────────────────────────

    /** DELIVERED, RELAYED, DELAYED, BOUNCED, or null if the message is not a delivery report. */
    static String kind(GraphMailClient.InboxMessage m) {
        String cls = m.messageClass() == null ? "" : m.messageClass().toUpperCase();
        String subj = m.subject() == null ? "" : m.subject().toLowerCase().strip();
        if (cls.startsWith("REPORT.") && (cls.contains(".IPNRN") || cls.contains(".IPNNRN"))) return null;  // read receipts
        if (cls.endsWith(".NDR") || subj.startsWith("undeliverable") || subj.startsWith("not delivered")
                || subj.startsWith("delivery status notification (failure)") || subj.startsWith("failure notice")
                || subj.startsWith("returned mail")) return "BOUNCED";
        if (cls.contains("DELAYED") || subj.startsWith("delivery delayed") || subj.startsWith("delayed")
                || subj.startsWith("delivery status notification (delay)")) return "DELAYED";
        if (cls.contains("RELAYED") || subj.startsWith("relayed")
                || subj.startsWith("delivery status notification (relay)")) return "RELAYED";
        if (cls.endsWith(".DR") || subj.startsWith("delivered")
                || subj.startsWith("delivery status notification (success)")) return "DELIVERED";
        return null;
    }

    /** The tracker mail this report is about: by Message-ID, else by subject. */
    private InvoiceMailLog match(GraphMailClient.InboxMessage m, List<InvoiceMailLog> tracked) {
        Set<String> ids = new HashSet<>();
        for (String h : List.of("in-reply-to", "references", "x-ms-exchange-original-message-id")) {
            Matcher x = MESSAGE_ID.matcher(m.headers().getOrDefault(h, ""));
            while (x.find()) ids.add(x.group().toLowerCase());
        }
        String body = m.body() == null ? "" : m.body().toLowerCase();
        for (InvoiceMailLog l : tracked) {
            String mid = l.getInternetMessageId();
            if (mid == null) continue;
            if (ids.contains(mid.toLowerCase()) || body.contains(mid.toLowerCase())) return l;
        }
        String subject = PREFIX.matcher(m.subject() == null ? "" : m.subject().strip()).replaceFirst("").strip();
        if (subject.isEmpty()) return null;
        LocalDateTime received = LocalDateTime.ofInstant(m.received(), ZoneId.systemDefault());
        return tracked.stream()   // newest first, so this is the latest mail with that subject sent before the report
                .filter(l -> subject.equalsIgnoreCase(nz(l.getSubject()).strip()))
                .filter(l -> !l.getSentAt().isAfter(received.plusMinutes(1)))
                .findFirst().orElse(null);
    }

    /** Every log row of the mail {@code mail} is part of. */
    private static List<InvoiceMailLog> sameMail(InvoiceMailLog mail, List<InvoiceMailLog> tracked) {
        String mid = mail.getInternetMessageId();
        if (mid == null) return List.of(mail);
        return tracked.stream().filter(l -> mid.equals(l.getInternetMessageId())).toList();
    }

    // ── recording ────────────────────────────────────────────────────────

    private boolean apply(InvoiceMailLog mail, GraphMailClient.InboxMessage m, String kind) {
        Map<String, Recipient> state = recipients(mail);
        List<String> all = new ArrayList<>(state.keySet());
        String body = m.body() == null ? "" : m.body();
        // Only the report's own part names the recipients it is about; the quoted original lists everyone.
        Matcher orig = ORIGINAL.matcher(body);
        String lower = (orig.find() ? body.substring(0, orig.start()) : body).toLowerCase();
        List<String> named = all.stream().filter(a -> lower.contains(a.toLowerCase())).toList();
        List<String> affected = named.isEmpty() ? all : named;
        String detail = kind.equals("BOUNCED") ? bounceReason(body) : kind.equals("DELAYED") ? delayReason(body) : null;
        if (detail != null) {
            Matcher d = BAD_DOMAIN.matcher(detail);
            if (d.find()) {
                String domain = "@" + d.group(1).toLowerCase();
                List<String> inDomain = all.stream().filter(a -> a.toLowerCase().endsWith(domain)).toList();
                if (!inDomain.isEmpty()) affected = inDomain;
            }
        }
        String at = LocalDateTime.ofInstant(m.received(), ZoneId.systemDefault()).withNano(0).toString();

        boolean changed = false;
        for (String a : affected) {
            Recipient old = state.get(a);
            if (old != null && rank(old.status()) > rank(kind)) continue;
            if (old != null && old.status().equals(kind) && Objects.equals(old.detail(), detail)) continue;
            state.put(a, new Recipient(kind, detail, at));
            changed = true;
        }
        if (!changed) return false;
        store(mail, state);
        return true;
    }

    /** Every recipient of the mail, with what is known so far. */
    Map<String, Recipient> recipients(InvoiceMailLog mail) {
        Map<String, Recipient> state = new LinkedHashMap<>();
        for (String a : InvoiceMailService.addresses(mail.getToEmails())) state.put(a.toLowerCase(), new Recipient("PENDING", null, null));
        for (String a : InvoiceMailService.addresses(mail.getCcEmails())) state.putIfAbsent(a.toLowerCase(), new Recipient("PENDING", null, null));
        if (mail.getDeliveryJson() != null) {
            try {
                Map<String, Recipient> saved = mapper.readValue(mail.getDeliveryJson(), new TypeReference<>() {});
                state.putAll(saved);
            } catch (Exception ignored) { /* rebuilt from the next report */ }
        }
        return state;
    }

    private void store(InvoiceMailLog mail, Map<String, Recipient> state) {
        Set<String> to = new HashSet<>();
        InvoiceMailService.addresses(mail.getToEmails()).forEach(a -> to.add(a.toLowerCase()));
        // Only the customer's (To) addresses decide whether the invoice reached them; a colleague's
        // CC copy that bounces is reported but does not make the mail "Bounced".
        List<String> bounced = state.entrySet().stream()
                .filter(e -> e.getValue().status().equals("BOUNCED") && to.contains(e.getKey()))
                .map(e -> e.getKey() + (e.getValue().detail() == null ? "" : " — " + e.getValue().detail())).toList();
        List<String> ccBounced = state.entrySet().stream()
                .filter(e -> e.getValue().status().equals("BOUNCED") && !to.contains(e.getKey()))
                .map(e -> e.getKey() + (e.getValue().detail() == null ? "" : " — " + e.getValue().detail())).toList();
        boolean toConfirmed = state.entrySet().stream().filter(e -> to.contains(e.getKey()))
                .allMatch(e -> rank(e.getValue().status()) >= rank("RELAYED"));
        boolean delayed = state.entrySet().stream()
                .anyMatch(e -> e.getValue().status().equals("DELAYED") && to.contains(e.getKey()));

        String overall = !bounced.isEmpty() ? "BOUNCED" : toConfirmed ? "DELIVERED" : delayed ? "DELAYED" : "PENDING";
        String detail = !bounced.isEmpty() ? "Bounced: " + String.join("; ", bounced)
                : delayed ? "Delayed: " + String.join(", ", state.entrySet().stream()
                        .filter(e -> e.getValue().status().equals("DELAYED")).map(Map.Entry::getKey).toList())
                : null;
        if (!ccBounced.isEmpty())
            detail = (detail == null ? "" : detail + " · ") + "CC bounced: " + String.join("; ", ccBounced);
        try {
            mail.setDeliveryJson(mapper.writeValueAsString(state));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        mail.setDeliveryStatus(overall);
        mail.setDeliveryDetail(detail == null || detail.length() <= 2000 ? detail : detail.substring(0, 2000));
        mail.setDeliveryUpdatedAt(LocalDateTime.now());
    }

    /** The most useful line of a bounce: the server's reason, else the human summary. */
    static String bounceReason(String body) {
        Matcher r = REMOTE.matcher(body);
        if (r.find()) return cut(r.group(1).strip());
        String friendly = null;
        for (String line : body.split("\\r?\\n")) {
            String t = line.strip();
            if (t.isEmpty()) continue;
            Matcher c = SMTP_CODE.matcher(t);
            if (c.find()) return cut(c.group().strip());
            String l = t.toLowerCase();
            if (friendly == null && (l.contains("wasn't found") || l.contains("does not exist") || l.contains("mailbox is full")
                    || l.contains("rejected") || l.contains("blocked") || l.contains("couldn't be delivered")
                    || l.contains("could not be delivered") || l.contains("unknown user") || l.contains("not found")))
                friendly = t;
        }
        return friendly == null ? "Returned as undeliverable" : cut(friendly);
    }

    private static String delayReason(String body) {
        for (String line : body.split("\\r?\\n")) {
            String t = line.strip();
            if (t.toLowerCase().contains("will") && t.toLowerCase().contains("try")) return cut(t);
        }
        return "Delivery delayed; Outlook is still retrying";
    }

    // ── watermark ────────────────────────────────────────────────────────

    private Instant watermark(List<InvoiceMailLog> tracked) {
        Optional<Instant> saved = settings.findById(KEY_WATERMARK).map(AppSetting::getValue).flatMap(v -> {
            try { return Optional.of(Instant.parse(v)); } catch (Exception e) { return Optional.empty(); }
        });
        if (saved.isPresent()) return saved.get();
        // First run: start from the oldest tracked mail.
        LocalDateTime oldest = tracked.get(tracked.size() - 1).getSentAt();
        return oldest.atZone(ZoneId.systemDefault()).toInstant().minus(Duration.ofMinutes(5));
    }

    private void saveWatermark(Instant at) {
        settings.save(AppSetting.builder().key(KEY_WATERMARK).value(at.toString())
                .updatedAt(LocalDateTime.now()).updatedBy("delivery-reports").build());
    }

    static int rank(String status) { return RANK.getOrDefault(status, 0); }

    private static String cut(String s) { return s.length() <= 300 ? s : s.substring(0, 300) + "…"; }

    private static String nz(String s) { return s == null ? "" : s; }
}
