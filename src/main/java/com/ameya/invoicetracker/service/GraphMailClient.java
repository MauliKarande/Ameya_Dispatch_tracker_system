package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.entity.AppSetting;
import com.ameya.invoicetracker.exception.BadRequestException;
import com.ameya.invoicetracker.repository.AppSettingRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Sends mail as the accounts mailbox through Microsoft Graph.
 *
 * Exchange Online no longer accepts a plain username/password over SMTP, so the mailbox is reached
 * through an Entra app registration in one of two ways:
 *
 *  - Signed-in mailbox (default): the accountant clicks "Connect mailbox", opens the Microsoft
 *    device-login page in the Chrome profile where accounts@ is already signed in, and types the
 *    code shown. The refresh token that comes back is kept in app_settings and renewed on every use,
 *    so the connection lasts until someone revokes it or it sits unused for 90 days.
 *  - App-only: if a client secret is configured, the app sends as the From mailbox with
 *    application permission Mail.Send and no sign-in at all.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class GraphMailClient {

    private static final String GRAPH = "https://graph.microsoft.com/v1.0";
    private static final String LOGIN = "https://login.microsoftonline.com/";
    /**
     * Mail.ReadWrite lets the tracker read the delivery reports Outlook puts in the inbox and file
     * them away. A mailbox connected before that was added keeps sending on the old scope until
     * someone reconnects it.
     */
    private static final String DELEGATED_SCOPE =
            "offline_access https://graph.microsoft.com/Mail.Send https://graph.microsoft.com/Mail.ReadWrite https://graph.microsoft.com/User.Read";
    private static final String SEND_ONLY_SCOPE =
            "offline_access https://graph.microsoft.com/Mail.Send https://graph.microsoft.com/User.Read";

    /** Delivery reports for invoice mails are moved here so they do not fill the inbox. */
    static final String REPORT_FOLDER = "Invoice delivery reports";

    /** Graph refuses a sendMail body over 4 MB; base64 inflates attachments by a third. */
    private static final long MAX_ATTACHMENT_BYTES = 2_900_000;

    static final String KEY_REFRESH = "mail.graph.refresh_token";
    static final String KEY_ACCOUNT = "mail.graph.account";
    static final String KEY_TENANT  = "mail.graph.tenant_id";
    static final String KEY_CLIENT  = "mail.graph.client_id";
    static final String KEY_SCOPE   = "mail.graph.scope";
    static final String KEY_FOLDER  = "mail.graph.report_folder_id";

    private static final Pattern GUID =
            Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private final AppSettingRepository settings;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).build();

    @Value("${app.mail.graph.tenant-id:organizations}") private String propTenantId;
    @Value("${app.mail.graph.client-id:}")              private String propClientId;
    @Value("${app.mail.graph.client-secret:}")          private String clientSecret;
    @Value("${app.mail.from:accounts@ameyaengineers.com}") private String from;

    private String accessToken;
    private Instant accessTokenExpiry = Instant.EPOCH;

    /** The device-login in progress, if the accountant has started one. */
    private String pendingDeviceCode;
    private Instant pendingDeviceExpiry = Instant.EPOCH;

    public record Attachment(String name, byte[] bytes) {}

    /** One message from the inbox, with its body as plain text. */
    public record InboxMessage(String id, String subject, Instant received, String messageClass,
                               Map<String, String> headers, String body) {}

    // ── status ───────────────────────────────────────────────────────────

    public boolean appOnly() { return !isBlank(clientSecret); }

    public boolean configured() { return !isBlank(clientId()); }

    /** IDs saved from the Set up Outlook dialog win over application.properties. */
    private String tenantId() {
        return settings.findById(KEY_TENANT).map(AppSetting::getValue).filter(v -> !isBlank(v))
                .orElse(isBlank(propTenantId) ? "organizations" : propTenantId.strip());
    }

    private String clientId() {
        return settings.findById(KEY_CLIENT).map(AppSetting::getValue).filter(v -> !isBlank(v))
                .orElse(propClientId == null ? "" : propClientId.strip());
    }

    /** Saves the app registration IDs. A different app means any existing sign-in is void. */
    public synchronized Map<String, Object> saveConfig(String tenant, String client, String who) {
        String c = client == null ? "" : client.strip();
        String t = tenant == null || tenant.isBlank() ? "organizations" : tenant.strip();
        if (!GUID.matcher(c).matches())
            throw new BadRequestException("Application (client) ID should look like 1a2b3c4d-1234-5678-9abc-1234567890ab");
        if (!GUID.matcher(t).matches() && !t.equals("organizations") && !t.matches("^[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$"))
            throw new BadRequestException("Directory (tenant) ID should be a GUID like the client ID, or your domain such as ameyaengineers.com");
        boolean changed = !c.equalsIgnoreCase(clientId()) || !t.equalsIgnoreCase(tenantId());
        save(KEY_CLIENT, c, who);
        save(KEY_TENANT, t, who);
        if (changed) {
            settings.findById(KEY_REFRESH).ifPresent(settings::delete);
            settings.findById(KEY_ACCOUNT).ifPresent(settings::delete);
            settings.findById(KEY_SCOPE).ifPresent(settings::delete);
            settings.findById(KEY_FOLDER).ifPresent(settings::delete);
            accessToken = null;
            accessTokenExpiry = Instant.EPOCH;
        }
        log.info("Invoice mail: Outlook app registration set to client {} tenant {} by {}", c, t, who);
        return status();
    }

    public String from() { return from; }

    /** Mailbox signed in through device login, or null. */
    public String connectedAccount() {
        if (appOnly()) return from;
        return settings.findById(KEY_REFRESH).map(AppSetting::getValue).filter(v -> !isBlank(v)).isPresent()
                ? settings.findById(KEY_ACCOUNT).map(AppSetting::getValue).orElse("(unknown account)")
                : null;
    }

    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("configured", configured());
        m.put("mode", appOnly() ? "APP" : "SIGNED_IN_MAILBOX");
        m.put("from", from);
        m.put("clientId", clientId());
        m.put("tenantId", tenantId());
        String acct = configured() ? connectedAccount() : null;
        m.put("connected", acct != null);
        m.put("account", acct);
        m.put("accountMatchesFrom", acct != null && acct.equalsIgnoreCase(from));
        m.put("deliveryTracking", acct != null && canReadMailbox());
        return m;
    }

    /**
     * Whether the connection may read the mailbox, which delivery tracking needs. App-only mode is
     * assumed to have Mail.ReadWrite; Graph's 403 is logged if it does not.
     */
    public boolean canReadMailbox() {
        if (appOnly()) return true;
        return settings.findById(KEY_SCOPE).map(AppSetting::getValue)
                .map(v -> v.toLowerCase().contains("mail.readwrite")).orElse(false);
    }

    // ── device login ─────────────────────────────────────────────────────

    /** Starts a device login. Returns the code and page the accountant needs. */
    public synchronized Map<String, Object> startDeviceLogin() {
        requireConfigured();
        if (appOnly()) throw new BadRequestException("Mail is set up with an app secret; no sign-in is needed.");
        JsonNode r = postForm(LOGIN + tenantId() + "/oauth2/v2.0/devicecode",
                Map.of("client_id", clientId(), "scope", DELEGATED_SCOPE));
        if (r.has("error")) throw new BadRequestException("Microsoft refused the sign-in request: " + describe(r));
        pendingDeviceCode = r.path("device_code").asText();
        pendingDeviceExpiry = Instant.now().plusSeconds(r.path("expires_in").asLong(900));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("userCode", r.path("user_code").asText());
        m.put("verificationUri", r.path("verification_uri").asText("https://microsoft.com/devicelogin"));
        m.put("interval", r.path("interval").asInt(5));
        m.put("expiresIn", r.path("expires_in").asInt(900));
        m.put("message", r.path("message").asText());
        return m;
    }

    /** One poll of the device login: PENDING, CONNECTED (with account), or an error. */
    public synchronized Map<String, Object> pollDeviceLogin(String who) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (pendingDeviceCode == null || Instant.now().isAfter(pendingDeviceExpiry)) {
            pendingDeviceCode = null;
            m.put("state", "EXPIRED");
            return m;
        }
        JsonNode r = postForm(LOGIN + tenantId() + "/oauth2/v2.0/token", Map.of(
                "grant_type", "urn:ietf:params:oauth:grant-type:device_code",
                "client_id", clientId(),
                "device_code", pendingDeviceCode));
        String err = r.path("error").asText("");
        if ("authorization_pending".equals(err) || "slow_down".equals(err)) {
            m.put("state", "PENDING");
            return m;
        }
        pendingDeviceCode = null;
        if (!err.isEmpty()) {
            m.put("state", "FAILED");
            m.put("message", describe(r));
            return m;
        }
        acceptTokens(r, who);
        String account = whoAmI();
        save(KEY_ACCOUNT, account, who);
        log.info("Invoice mail: mailbox {} connected by {}", account, who);
        m.put("state", "CONNECTED");
        m.put("account", account);
        m.put("accountMatchesFrom", account.equalsIgnoreCase(from));
        return m;
    }

    public synchronized void disconnect(String who) {
        settings.findById(KEY_REFRESH).ifPresent(settings::delete);
        settings.findById(KEY_ACCOUNT).ifPresent(settings::delete);
        settings.findById(KEY_SCOPE).ifPresent(settings::delete);
        settings.findById(KEY_FOLDER).ifPresent(settings::delete);
        accessToken = null;
        accessTokenExpiry = Instant.EPOCH;
        log.info("Invoice mail: mailbox disconnected by {}", who);
    }

    // ── sending ──────────────────────────────────────────────────────────

    /**
     * Sends the mail and returns its Message-ID, or null when the connection cannot create drafts
     * (connected before delivery tracking) and the mail went out untracked.
     *
     * The mail is created as a draft first, because sendMail returns nothing to identify the mail
     * by, and a delivery receipt is requested so the receiving server reports back.
     */
    public String send(List<String> to, List<String> cc, String subject, String html,
                       List<Attachment> attachments, String who) {
        requireConfigured();
        if (to.isEmpty()) throw new BadRequestException("No recipient address");
        long total = attachments.stream().mapToLong(a -> a.bytes().length).sum();
        if (total > MAX_ATTACHMENT_BYTES)
            throw new BadRequestException(String.format(
                    "Attachments come to %.1f MB; Outlook's limit for this route is about 3 MB per mail. "
                    + "Send the splits one per mail instead.", total / 1_048_576.0));

        ObjectNode message = mapper.createObjectNode();
        message.put("subject", subject);
        ObjectNode body = message.putObject("body");
        body.put("contentType", "HTML");
        body.put("content", html);
        message.set("toRecipients", recipients(to));
        if (!cc.isEmpty()) message.set("ccRecipients", recipients(cc));
        ArrayNode att = message.putArray("attachments");
        for (Attachment a : attachments) {
            ObjectNode n = att.addObject();
            n.put("@odata.type", "#microsoft.graph.fileAttachment");
            n.put("name", a.name());
            n.put("contentType", "application/pdf");
            n.put("contentBytes", Base64.getEncoder().encodeToString(a.bytes()));
        }

        if (canReadMailbox()) {
            message.put("isDeliveryReceiptRequested", true);
            HttpResponse<String> draft = post(mailbox() + "/messages", message.toString(), who);
            if (draft.statusCode() == 201) {
                JsonNode d = readTree(draft.body());
                String draftId = d.path("id").asText();
                HttpResponse<String> sent = post(mailbox() + "/messages/" + enc(draftId) + "/send", "", who);
                if (sent.statusCode() != 202 && sent.statusCode() != 200) {
                    request(HttpRequest.newBuilder(URI.create(mailbox() + "/messages/" + enc(draftId)))
                            .header("Authorization", "Bearer " + token(who)).DELETE());
                    throw new BadRequestException("Outlook refused the mail (HTTP " + sent.statusCode() + "): "
                            + graphError(sent.body()));
                }
                String mid = d.path("internetMessageId").asText("");
                return mid.isEmpty() ? null : mid;
            }
            if (draft.statusCode() != 403)
                throw new BadRequestException("Outlook refused the mail (HTTP " + draft.statusCode() + "): "
                        + graphError(draft.body()));
            log.warn("Invoice mail: no permission to create drafts, sending without delivery tracking");
            message.remove("isDeliveryReceiptRequested");
        }

        ObjectNode payload = mapper.createObjectNode();
        payload.set("message", message);
        payload.put("saveToSentItems", true);
        HttpResponse<String> res = post(mailbox() + "/sendMail", payload.toString(), who);
        if (res.statusCode() != 202 && res.statusCode() != 200) {
            throw new BadRequestException("Outlook refused the mail (HTTP " + res.statusCode() + "): "
                    + graphError(res.body()));
        }
        return null;
    }

    /**
     * A plain internal mail (IT alerts): no attachments and no delivery receipt, so nothing comes
     * back into the invoice delivery-report flow.
     */
    public void sendSimple(List<String> to, String subject, String html, String who) {
        requireConfigured();
        if (to.isEmpty()) throw new BadRequestException("No recipient address");
        ObjectNode message = mapper.createObjectNode();
        message.put("subject", subject);
        ObjectNode body = message.putObject("body");
        body.put("contentType", "HTML");
        body.put("content", html);
        message.set("toRecipients", recipients(to));
        ObjectNode payload = mapper.createObjectNode();
        payload.set("message", message);
        payload.put("saveToSentItems", true);
        HttpResponse<String> res = post(mailbox() + "/sendMail", payload.toString(), who);
        if (res.statusCode() != 202 && res.statusCode() != 200)
            throw new BadRequestException("Outlook refused the mail (HTTP " + res.statusCode() + "): "
                    + graphError(res.body()));
    }

    // ── reading delivery reports ─────────────────────────────────────────

    /** Inbox messages received at or after {@code since}, oldest first, at most {@code max}. */
    public List<InboxMessage> inboxSince(Instant since, int max) {
        String filter = "receivedDateTime ge " + since.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String url = mailbox() + "/mailFolders/inbox/messages"
                + "?$filter=" + enc(filter)
                + "&$orderby=" + enc("receivedDateTime asc")
                + "&$top=50"
                + "&$select=" + enc("id,subject,receivedDateTime,internetMessageHeaders,body")
                + "&$expand=" + enc("singleValueExtendedProperties($filter=id eq 'String 0x001A')");
        List<InboxMessage> out = new ArrayList<>();
        while (url != null && out.size() < max) {
            HttpResponse<String> res = request(HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + token("delivery-reports"))
                    .header("Prefer", "outlook.body-content-type=\"text\"")
                    .GET());
            if (res.statusCode() != 200)
                throw new BadRequestException("Could not read the inbox (HTTP " + res.statusCode() + "): " + graphError(res.body()));
            JsonNode page = readTree(res.body());
            for (JsonNode m : page.path("value")) {
                Map<String, String> headers = new LinkedHashMap<>();
                for (JsonNode h : m.path("internetMessageHeaders"))
                    headers.merge(h.path("name").asText().toLowerCase(), h.path("value").asText(), (a, b) -> a + " " + b);
                String cls = "";
                for (JsonNode p : m.path("singleValueExtendedProperties")) cls = p.path("value").asText("");
                out.add(new InboxMessage(m.path("id").asText(), m.path("subject").asText(""),
                        Instant.parse(m.path("receivedDateTime").asText()), cls, headers,
                        m.path("body").path("content").asText("")));
            }
            url = page.hasNonNull("@odata.nextLink") ? page.path("@odata.nextLink").asText() : null;
        }
        return out;
    }

    /** Files a processed delivery report away in the report folder. Failures are only logged. */
    public void moveToReportFolder(String messageId) {
        try {
            String body = mapper.createObjectNode().put("destinationId", reportFolderId()).toString();
            HttpResponse<String> res = post(mailbox() + "/messages/" + enc(messageId) + "/move", body, "delivery-reports");
            if (res.statusCode() >= 300) {
                // The folder may have been deleted by hand; find or make it again next time.
                settings.findById(KEY_FOLDER).ifPresent(settings::delete);
                log.warn("Invoice mail: could not file delivery report: HTTP {} {}", res.statusCode(), graphError(res.body()));
            }
        } catch (Exception e) {
            log.warn("Invoice mail: could not file delivery report: {}", e.getMessage());
        }
    }

    private synchronized String reportFolderId() {
        String saved = settings.findById(KEY_FOLDER).map(AppSetting::getValue).orElse(null);
        if (!isBlank(saved)) return saved;
        String find = mailbox() + "/mailFolders?$filter=" + enc("displayName eq '" + REPORT_FOLDER + "'");
        HttpResponse<String> res = request(HttpRequest.newBuilder(URI.create(find))
                .header("Authorization", "Bearer " + token("delivery-reports")).GET());
        JsonNode list = readTree(res.body()).path("value");
        String folderId;
        if (list.size() > 0) {
            folderId = list.get(0).path("id").asText();
        } else {
            HttpResponse<String> made = post(mailbox() + "/mailFolders",
                    mapper.createObjectNode().put("displayName", REPORT_FOLDER).toString(), "delivery-reports");
            if (made.statusCode() != 201)
                throw new BadRequestException("Could not create the " + REPORT_FOLDER + " folder: " + graphError(made.body()));
            folderId = readTree(made.body()).path("id").asText();
        }
        save(KEY_FOLDER, folderId, "delivery-reports");
        return folderId;
    }

    private String mailbox() {
        return appOnly() ? GRAPH + "/users/" + enc(from) : GRAPH + "/me";
    }

    // HTTP/1.1 because over HTTP/2 Java omits Content-Length on an empty body, and Graph answers
    // the empty-bodied draft /send with 411 Length Required.
    private HttpResponse<String> post(String url, String json, String who) {
        return request(HttpRequest.newBuilder(URI.create(url))
                .version(HttpClient.Version.HTTP_1_1)
                .header("Authorization", "Bearer " + token(who))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(90))
                .POST(HttpRequest.BodyPublishers.ofString(json)));
    }

    private JsonNode readTree(String body) {
        try {
            return mapper.readTree(body);
        } catch (Exception e) {
            throw new BadRequestException("Unexpected reply from Outlook");
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** Renews the mailbox sign-in so it never lapses from disuse. Failures are only logged. */
    public void keepAlive() {
        if (!configured() || appOnly() || connectedAccount() == null) return;
        try {
            synchronized (this) { accessToken = null; }
            token("keep-alive");
            log.info("Invoice mail: mailbox sign-in renewed");
        } catch (Exception e) {
            log.warn("Invoice mail: could not renew the mailbox sign-in: {}", e.getMessage());
        }
    }

    // ── tokens ───────────────────────────────────────────────────────────

    private synchronized String token(String who) {
        if (accessToken != null && Instant.now().isBefore(accessTokenExpiry.minusSeconds(120))) return accessToken;
        JsonNode r;
        if (appOnly()) {
            r = postForm(LOGIN + tenantId() + "/oauth2/v2.0/token", Map.of(
                    "grant_type", "client_credentials",
                    "client_id", clientId(),
                    "client_secret", clientSecret,
                    "scope", "https://graph.microsoft.com/.default"));
        } else {
            String refresh = settings.findById(KEY_REFRESH).map(AppSetting::getValue).orElse(null);
            if (isBlank(refresh))
                throw new BadRequestException("The accounts mailbox is not connected. Click \"Connect mailbox\" first.");
            r = postForm(LOGIN + tenantId() + "/oauth2/v2.0/token", Map.of(
                    "grant_type", "refresh_token",
                    "client_id", clientId(),
                    "refresh_token", refresh,
                    "scope", canReadMailbox() ? DELEGATED_SCOPE : SEND_ONLY_SCOPE));
        }
        if (r.has("error")) {
            if (!appOnly() && "invalid_grant".equals(r.path("error").asText())) {
                settings.deleteById(KEY_REFRESH);
                throw new BadRequestException("The mailbox sign-in has expired or was revoked. Click \"Connect mailbox\" again.");
            }
            throw new BadRequestException("Could not get an Outlook token: " + describe(r));
        }
        acceptTokens(r, who);
        return accessToken;
    }

    private void acceptTokens(JsonNode r, String who) {
        accessToken = r.path("access_token").asText();
        accessTokenExpiry = Instant.now().plusSeconds(r.path("expires_in").asLong(3600));
        String refresh = r.path("refresh_token").asText("");
        if (!refresh.isEmpty()) save(KEY_REFRESH, refresh, who);
        String granted = r.path("scope").asText("");
        if (!appOnly() && !granted.isEmpty()) save(KEY_SCOPE, granted, who);
    }

    private String whoAmI() {
        HttpResponse<String> res = request(HttpRequest.newBuilder(URI.create(GRAPH + "/me?$select=mail,userPrincipalName"))
                .header("Authorization", "Bearer " + accessToken).GET());
        try {
            JsonNode me = mapper.readTree(res.body());
            String mail = me.path("mail").asText("");
            return mail.isEmpty() ? me.path("userPrincipalName").asText("(unknown account)") : mail;
        } catch (Exception e) {
            return "(unknown account)";
        }
    }

    // ── plumbing ─────────────────────────────────────────────────────────

    private JsonNode postForm(String url, Map<String, String> form) {
        String body = form.entrySet().stream()
                .map(e -> URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpResponse<String> res = request(HttpRequest.newBuilder(URI.create(url))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)));
        try {
            return mapper.readTree(res.body());
        } catch (Exception e) {
            throw new BadRequestException("Unexpected reply from Microsoft sign-in (HTTP " + res.statusCode() + ")");
        }
    }

    private HttpResponse<String> request(HttpRequest.Builder b) {
        try {
            return http.send(b.timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BadRequestException("Interrupted while contacting Microsoft");
        } catch (Exception e) {
            throw new BadRequestException("Could not reach Microsoft 365 from the server: " + e.getMessage());
        }
    }

    private ArrayNode recipients(List<String> addrs) {
        ArrayNode a = mapper.createArrayNode();
        addrs.forEach(x -> a.addObject().putObject("emailAddress").put("address", x));
        return a;
    }

    private void save(String key, String value, String who) {
        settings.save(AppSetting.builder().key(key).value(value)
                .updatedAt(LocalDateTime.now()).updatedBy(who).build());
    }

    private void requireConfigured() {
        if (!configured())
            throw new BadRequestException("Outlook mail is not set up yet. Click \"Set up Outlook\" at the top right of this page.");
    }

    private String graphError(String body) {
        try {
            JsonNode e = mapper.readTree(body).path("error");
            return e.path("code").asText("") + " — " + e.path("message").asText(body);
        } catch (Exception ex) {
            return body;
        }
    }

    private static String describe(JsonNode r) {
        String d = r.path("error_description").asText(r.path("error").asText("unknown error"));
        int nl = d.indexOf("\r\n");
        return nl > 0 ? d.substring(0, nl) : d;
    }

    private static boolean isBlank(String s) { return s == null || s.isBlank(); }
}
