package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.InvoiceMailDTO;
import com.ameya.invoicetracker.entity.*;
import com.ameya.invoicetracker.exception.BadRequestException;
import com.ameya.invoicetracker.exception.ResourceNotFoundException;
import com.ameya.invoicetracker.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Emails finished invoices to customers from the accounts mailbox.
 *
 * The invoice that goes out is the PDF attached to the DL; for Sulzer companies it is the PO-wise
 * split invoices instead, unless the invoice has only one PO; each split goes in a mail of its own.
 * The subject is the file name of the invoice or split attached,
 * the body and signature come from the template the accountant keeps on the Mail Template tab.
 *
 * Mails go out by themselves when the store marks a DL's collection done (InvoiceAutoMailService),
 * except for monthly customers (Trillium UK), whose invoices of a month go together in one mail on
 * the first working day of the next month.
 *
 * While app.mail.test-mode is on, only company addresses receive mail, with a banner saying where it
 * would have gone, and such sends do not count as the invoice having been mailed. Real sends are
 * then followed up by InvoiceMailDeliveryService, which records whether each one was delivered.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InvoiceMailService {

    static final String KEY_BODY       = "mail.template.body";
    static final String KEY_SIGNATURE  = "mail.template.signature";
    static final String KEY_DEFAULT_CC = "mail.template.default_cc";
    static final String KEY_HOLIDAYS   = "mail.holidays";

    /** Who the log shows as sender for mails the tracker sends by itself. */
    static final String AUTO = "Auto mail";

    private static final String DEFAULT_BODY =
            "Dear Sir/Madam,\n\n"
            + "Please find attached our invoice {invoiceNo} dated {invoiceDate} for your kind reference and further processing.\n\n"
            + "Attachment(s): {attachments}\n\n"
            + "Kindly acknowledge receipt of this mail.";
    private static final String DEFAULT_SIGNATURE =
            "Thanks & Regards,\n"
            + "Accounts Department\n"
            + "Ameya Precision Engineers Limited\n"
            + "accounts@ameyaengineers.com";

    private static final Pattern EMAIL =
            Pattern.compile("^[A-Za-z0-9._%+'&-]+@[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*\\.[A-Za-z]{2,}$");
    /** Endings that are nearly always a slip of the finger for .com. */
    private static final Pattern TYPO_TLD = Pattern.compile("(?i)\\.(con|cmo|ocm|cpm|comm|vom|xom)$");
    private static final Pattern ANGLE = Pattern.compile("<\\s*(?:mailto:)?([^<>\\s]+@[^<>\\s]+)\\s*>");
    /** Mails still waiting for a report after this long very likely arrived. */
    private static final java.time.Duration NO_BOUNCE_AFTER = java.time.Duration.ofHours(24);
    private static final int MAX_LIST = 1000;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd-MM-yyyy");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE dd-MM-yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm");
    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);
    private static final Pattern HOLIDAY_DATE = Pattern.compile("(\\d{1,2})[-/.](\\d{1,2})[-/.](\\d{4})");
    /** Outlook's limit for attachments sent the way GraphMailClient sends them. */
    private static final long MAX_MAIL_BYTES = 2_900_000;

    private final WorkOrderRepository workOrderRepository;
    private final FileStorageRepository fileStorageRepository;
    private final CustomerMailContactRepository contactRepository;
    private final CustomerRepository customerRepository;
    private final InvoiceMailLogRepository logRepository;
    private final AppSettingRepository settings;
    private final UserRepository userRepository;
    private final TallyCustomDataService customData;
    private final GraphMailClient graph;
    private final InvoiceSplitService splitService;
    private final CustomerMailContactHistoryRepository historyRepository;
    private final InvoiceMailDeliveryService deliveryService;

    /** PO count per invoice file id; a stored PDF never changes, so this never goes stale. */
    private final Map<Long, Integer> poCounts = new java.util.concurrent.ConcurrentHashMap<>();

    @Value("${app.mail.test-mode:true}")                         private boolean testMode;
    @Value("${app.mail.test-to:it@ameyaengineers.com}")          private String testTo;
    @Value("${app.mail.test-cc:nikhil.pande@ameyaengineers.com}") private String testCc;
    /** In test mode, addresses at this domain still receive the mail. */
    @Value("${app.mail.internal-domain:ameyaengineers.com}")     private String internalDomain;

    // ── queue ────────────────────────────────────────────────────────────

    public List<InvoiceMailDTO.Row> queue(LocalDate from, LocalDate to) {
        List<WorkOrder> wos = workOrderRepository.findInvoicedBetween(from, to);
        Map<Long, List<InvoiceMailLog>> logs = wos.isEmpty() ? Map.of()
                : logRepository.findForWorkOrders(wos.stream().map(WorkOrder::getId).toList())
                        .stream().collect(Collectors.groupingBy(InvoiceMailLog::getWorkOrderId));
        Map<String, CustomerMailContact> contacts = contactMap();

        List<InvoiceMailDTO.Row> rows = new ArrayList<>();
        for (WorkOrder wo : wos) {
            CustomerMailContact c = contactFor(wo.getCustomerName(), contacts);
            FileStorage pdf = invoicePdf(wo);
            List<FileStorage> splits = pdf == null ? List.of() : fileStorageRepository.findSplitsOf(pdf.getId());
            List<InvoiceMailLog> history = logs.getOrDefault(wo.getId(), List.of());
            InvoiceMailLog last = history.isEmpty() ? null : history.get(0);
            List<InvoiceMailLog> realSent = history.stream()
                    .filter(l -> "SENT".equals(l.getStatus()) && !l.isTestMode()).toList();
            boolean split = useSplit(wo, pdf, splits, c);

            rows.add(InvoiceMailDTO.Row.builder()
                    .workOrderId(wo.getId())
                    .woNumber(wo.getWoNumber())
                    .customerName(wo.getCustomerName())
                    .invoiceNumber(wo.getInvoiceNumber())
                    .invoiceDate(wo.getInvoiceDate())
                    .invoiceType(wo.getInvoiceType())
                    .shipmentMode(wo.getShipmentMode())
                    .currency(wo.getInvoiceCurrency())
                    .invoiceValue(wo.getInvoiceValueInCurrency())
                    .invoiceFileName(pdf == null ? null : pdf.getOriginalFileName())
                    .invoiceFileId(pdf == null ? null : pdf.getId())
                    .sendSplit(split)
                    .onePo(splitCustomer(c) && !split && pdf != null)
                    .mailPerSplit(split)
                    .splitCount(splits.size())
                    .to(c.getToEmails())
                    .cc(c.getCcEmails())
                    .contactMissing(addresses(c.getToEmails()).isEmpty())
                    .manualSender(nullIfBlank(c.getManualSender()))
                    .blocker(blocker(pdf, splits, c, split))
                    .lastStatus(last == null ? null : last.getStatus())
                    .lastTestMode(last != null && last.isTestMode())
                    .lastSentAt(last == null ? null : last.getSentAt())
                    .lastSentBy(last == null ? null : last.getSentBy())
                    .sentCount(realSent.size())
                    .delivery(delivery(realSent))
                    .deliveryDetail(realSent.stream().map(InvoiceMailLog::getDeliveryDetail).filter(Objects::nonNull)
                            .findFirst().orElse(null))
                    .build());
        }
        return rows;
    }

    // ── preview ──────────────────────────────────────────────────────────

    public InvoiceMailDTO.Preview preview(Long workOrderId) {
        WorkOrder wo = wo(workOrderId);
        CustomerMailContact c = contactFor(wo.getCustomerName(), contactMap());
        FileStorage pdf = invoicePdf(wo);
        List<FileStorage> splits = pdf == null ? List.of() : fileStorageRepository.findSplitsOf(pdf.getId());

        List<InvoiceMailDTO.Attachment> available = new ArrayList<>();
        if (pdf != null) available.add(attachment(pdf, "INVOICE"));
        splits.forEach(s -> available.add(attachment(s, "SPLIT")));

        List<String> warnings = new ArrayList<>();
        boolean split = useSplit(wo, pdf, splits, c);
        String b = blocker(pdf, splits, c, split);
        if (wo.isInvoiceCancelledFlag()) warnings.add("This invoice is cancelled and cannot be mailed.");
        if (b != null) warnings.add(b);
        available.stream().filter(a -> a.getSizeKb() < 0)
                .forEach(a -> warnings.add(a.getName() + " is no longer on the server."));
        long realSends = logRepository.findByWorkOrderIdOrderBySentAtDesc(wo.getId()).stream()
                .filter(l -> "SENT".equals(l.getStatus()) && !l.isTestMode()).count();
        if (realSends > 0) warnings.add("This invoice has already been mailed to the customer " + realSends + " time(s).");

        List<InvoiceMailDTO.Mail> mails = defaultMails(pdf, splits, c, split);
        List<FileStorage> firstFiles = mails.isEmpty() ? List.of() : files(wo, mails.get(0).getFileIds());

        return InvoiceMailDTO.Preview.builder()
                .workOrderId(wo.getId())
                .woNumber(wo.getWoNumber())
                .customerName(wo.getCustomerName())
                .invoiceNumber(wo.getInvoiceNumber())
                .to(c.getToEmails())
                .cc(mergeCc(c.getCcEmails()))
                .bodyHtml(renderBody(wo, firstFiles))
                .available(available)
                .mails(mails)
                .sendSplit(split)
                .mailPerSplit(split)
                .warnings(warnings)
                .testMode(testMode)
                .testTo(testTo)
                .testCc(testCc)
                .from(graph.from())
                .history(logRepository.findByWorkOrderIdOrderBySentAtDesc(wo.getId()).stream().map(this::toLog).toList())
                .build();
    }

    // ── send ─────────────────────────────────────────────────────────────

    public InvoiceMailDTO.Result send(Long workOrderId, InvoiceMailDTO.SendRequest req, String username) {
        WorkOrder wo = wo(workOrderId);
        String who = fullName(username);
        if (wo.isInvoiceCancelledFlag())
            throw new BadRequestException("Invoice " + wo.getInvoiceNumber() + " is cancelled and cannot be mailed");
        if (req.getMails() == null || req.getMails().isEmpty())
            throw new BadRequestException("Nothing to send — choose at least one invoice file");
        List<String> to = addresses(req.getTo());
        List<String> cc = addresses(req.getCc());
        validate(to, "To");
        validate(cc, "CC");
        checkOwnDomain(to, "To");
        checkOwnDomain(cc, "CC");
        if (to.isEmpty()) throw new BadRequestException("Enter at least one To address");
        if (!req.isResend() && !testMode) {
            long real = logRepository.findByWorkOrderIdOrderBySentAtDesc(wo.getId()).stream()
                    .filter(l -> "SENT".equals(l.getStatus()) && !l.isTestMode()).count();
            if (real > 0) throw new BadRequestException("This invoice was already mailed. Tick \"send again\" to resend it.");
        }

        int sent = 0;
        for (InvoiceMailDTO.Mail m : req.getMails()) {
            List<FileStorage> files = files(wo, m.getFileIds());
            if (files.isEmpty()) throw new BadRequestException("A mail has no attachment");
            String subject = m.getSubject() == null || m.getSubject().isBlank()
                    ? stripPdf(files.get(0).getOriginalFileName()) : m.getSubject().strip();
            String body = req.getBodyHtml() != null && !req.getBodyHtml().isBlank()
                    ? req.getBodyHtml() : renderBody(wo, files);
            deliver(wo, subject, body, to, cc, files, who);
            sent++;
        }
        return InvoiceMailDTO.Result.builder().workOrderId(wo.getId()).woNumber(wo.getWoNumber())
                .ok(true).mailsSent(sent)
                .message(sent + (sent == 1 ? " mail" : " mails") + " sent" + (testMode ? " to the test inbox" : ""))
                .build();
    }

    /** Sends each DL with its default mail(s); DLs that need attention are skipped, not guessed at. */
    public List<InvoiceMailDTO.Result> sendDefaults(List<Long> ids, String username) {
        String who = fullName(username);
        Map<String, CustomerMailContact> contacts = contactMap();
        List<InvoiceMailDTO.Result> results = new ArrayList<>();
        for (Long id : ids) {
            WorkOrder wo = workOrderRepository.findById(id).orElse(null);
            if (wo == null) continue;
            InvoiceMailDTO.Result.ResultBuilder r = InvoiceMailDTO.Result.builder()
                    .workOrderId(id).woNumber(wo.getWoNumber());
            try {
                if (wo.isInvoiceCancelledFlag()) {
                    results.add(r.ok(false).message("Skipped — invoice cancelled").build());
                    continue;
                }
                if (isMonthlyCustomer(wo.getCustomerName())) {
                    results.add(r.ok(false).message("Skipped — this customer's invoices go together in the monthly mail").build());
                    continue;
                }
                CustomerMailContact c = contactFor(wo.getCustomerName(), contacts);
                FileStorage pdf = invoicePdf(wo);
                List<FileStorage> splits = pdf == null ? List.of() : fileStorageRepository.findSplitsOf(pdf.getId());
                boolean split = useSplit(wo, pdf, splits, c);
                String b = blocker(pdf, splits, c, split);
                if (b != null) { results.add(r.ok(false).message("Skipped — " + b).build()); continue; }
                boolean already = logRepository.findByWorkOrderIdOrderBySentAtDesc(id).stream()
                        .anyMatch(l -> "SENT".equals(l.getStatus()) && !l.isTestMode());
                if (already && !testMode) { results.add(r.ok(false).message("Skipped — already mailed").build()); continue; }

                List<String> to = addresses(c.getToEmails());
                List<String> cc = addresses(mergeCc(c.getCcEmails()));
                int n = 0;
                for (InvoiceMailDTO.Mail m : defaultMails(pdf, splits, c, split)) {
                    List<FileStorage> files = files(wo, m.getFileIds());
                    deliver(wo, m.getSubject(), renderBody(wo, files), to, cc, files, who);
                    n++;
                }
                results.add(r.ok(true).mailsSent(n).message(n + (n == 1 ? " mail" : " mails") + " sent").build());
            } catch (Exception e) {
                results.add(r.ok(false).message(e.getMessage()).build());
            }
        }
        return results;
    }

    // ── automatic sending ────────────────────────────────────────────────

    /** What an automatic attempt came to: SENT, ALREADY_SENT, WAITING, FAILED or MONTHLY, with a note for the dashboard. */
    public record AutoResult(String status, String note) {}

    /**
     * Mails a DL whose collection has been marked done, with the same mail(s) the accountant would
     * send by default. A Sulzer invoice with several POs whose splits were never generated gets them
     * generated here; if they cannot be, the DL waits for the accountant. With resend, a DL already
     * mailed is mailed again.
     */
    public AutoResult autoSend(Long workOrderId, boolean resend) {
        WorkOrder wo = wo(workOrderId);
        if (wo.isInvoiceCancelledFlag()) return new AutoResult("WAITING", "Invoice cancelled");
        if (isMonthlyCustomer(wo.getCustomerName())) {
            YearMonth m = wo.getInvoiceDate() == null ? YearMonth.now() : YearMonth.from(wo.getInvoiceDate());
            return new AutoResult("MONTHLY", "Goes with the " + m.format(MONTH) + " invoices mail on "
                    + monthlyDueDate(m).format(DAY));
        }
        if (!resend && realSends(wo.getId()) > 0) return new AutoResult("ALREADY_SENT", null);

        CustomerMailContact c = contactFor(wo.getCustomerName(), contactMap());
        FileStorage pdf = invoicePdf(wo);
        List<FileStorage> splits = pdf == null ? List.of() : fileStorageRepository.findSplitsOf(pdf.getId());
        boolean split = useSplit(wo, pdf, splits, c);
        if (split && splits.isEmpty() && !addresses(c.getToEmails()).isEmpty()) {
            try {
                splitService.generate(wo, AUTO, false);
                splits = fileStorageRepository.findSplitsOf(pdf.getId());
            } catch (BadRequestException e) {
                return new AutoResult("WAITING", e.getMessage());
            }
        }
        String b = blocker(pdf, splits, c, split);
        if (b != null) return new AutoResult("WAITING", b);

        List<String> to = addresses(c.getToEmails());
        List<String> cc = addresses(mergeCc(c.getCcEmails()));
        try {
            for (InvoiceMailDTO.Mail m : defaultMails(pdf, splits, c, split)) {
                List<FileStorage> files = files(wo, m.getFileIds());
                deliver(wo, m.getSubject(), renderBody(wo, files), to, cc, files, AUTO);
            }
        } catch (Exception e) {
            return new AutoResult("FAILED", e.getMessage());
        }
        return new AutoResult("SENT", null);
    }

    /**
     * Mails each monthly customer its invoices dated in the month, all in one mail, or in parts
     * when the attachments outgrow Outlook's limit. Invoices already mailed are left out, and so are
     * those with no PDF (named in the summary). Throws, with the summary, if any mail failed, so
     * the caller tries again later; invoices that did go out are not sent twice.
     */
    public String sendMonthly(YearMonth month) {
        Map<String, List<WorkOrder>> byCustomer = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        workOrderRepository.findInvoicedBetween(month.atDay(1), month.atEndOfMonth()).stream()
                .filter(w -> isMonthlyCustomer(w.getCustomerName()))
                .sorted(Comparator.comparing(WorkOrder::getInvoiceDate).thenComparing(w -> nz(w.getInvoiceNumber())))
                .forEach(w -> byCustomer.computeIfAbsent(w.getCustomerName().strip(), k -> new ArrayList<>()).add(w));
        if (byCustomer.isEmpty()) return "No " + month.format(MONTH) + " invoices for monthly customers";

        Map<String, CustomerMailContact> contacts = contactMap();
        List<String> summary = new ArrayList<>();
        boolean failed = false;
        for (Map.Entry<String, List<WorkOrder>> e : byCustomer.entrySet()) {
            String customer = e.getKey();
            CustomerMailContact c = contactFor(customer, contacts);
            if (nullIfBlank(c.getManualSender()) != null) {
                summary.add(customer + ": mailed by hand by " + c.getManualSender().strip());
                continue;
            }
            List<String> to = addresses(c.getToEmails());
            if (to.isEmpty()) {
                summary.add(customer + ": no email address saved");
                failed = true;
                continue;
            }
            List<String> cc = addresses(mergeCc(c.getCcEmails()));

            List<WorkOrder> wos = new ArrayList<>();
            List<FileStorage> pdfs = new ArrayList<>();
            List<String> leftOut = new ArrayList<>();
            for (WorkOrder w : e.getValue()) {
                if (realSends(w.getId()) > 0) continue;
                FileStorage pdf = invoicePdf(w);
                if (pdf == null || !Files.exists(Paths.get(pdf.getFilePath()))) {
                    leftOut.add(nz(w.getInvoiceNumber()) + " (" + w.getWoNumber() + ", no PDF)");
                    continue;
                }
                wos.add(w);
                pdfs.add(pdf);
            }
            if (wos.isEmpty()) {
                summary.add(customer + ": nothing left to mail" + (leftOut.isEmpty() ? "" : "; no PDF for " + String.join(", ", leftOut)));
                continue;
            }

            List<List<Integer>> parts = partsUnderLimit(pdfs);
            int mailed = 0;
            for (int i = 0; i < parts.size(); i++) {
                List<WorkOrder> pw = parts.get(i).stream().map(wos::get).toList();
                List<FileStorage> pf = parts.get(i).stream().map(pdfs::get).toList();
                String subject = "Invoices for " + month.format(MONTH) + " - " + customer
                        + (parts.size() > 1 ? " (part " + (i + 1) + " of " + parts.size() + ")" : "");
                try {
                    deliver(pw, subject, renderMonthlyBody(customer, month, pw), to, cc, pf, AUTO);
                    mailed += pw.size();
                } catch (Exception ex) {
                    failed = true;
                    summary.add(customer + ": " + subject + " failed — " + ex.getMessage());
                }
            }
            summary.add(customer + ": " + mailed + " invoice(s) mailed in " + parts.size() + " mail(s)"
                    + (leftOut.isEmpty() ? "" : "; left out, no PDF: " + String.join(", ", leftOut)));
        }
        String s = String.join(" · ", summary);
        if (failed) throw new BadRequestException(s);
        return s;
    }

    /** Groups the files, in order, into mails that each stay under Outlook's attachment limit. */
    private static List<List<Integer>> partsUnderLimit(List<FileStorage> files) {
        List<List<Integer>> parts = new ArrayList<>();
        List<Integer> current = new ArrayList<>();
        long size = 0;
        for (int i = 0; i < files.size(); i++) {
            long s;
            try { s = Files.size(Paths.get(files.get(i).getFilePath())); } catch (Exception e) { s = 0; }
            if (!current.isEmpty() && size + s > MAX_MAIL_BYTES) {
                parts.add(current);
                current = new ArrayList<>();
                size = 0;
            }
            current.add(i);
            size += s;
        }
        if (!current.isEmpty()) parts.add(current);
        return parts;
    }

    private String renderMonthlyBody(String customer, YearMonth month, List<WorkOrder> wos) {
        StringBuilder list = new StringBuilder();
        for (WorkOrder w : wos) {
            list.append("• Invoice ").append(nz(w.getInvoiceNumber()))
                .append(" dated ").append(w.getInvoiceDate() == null ? "" : w.getInvoiceDate().format(DATE));
            if (w.getInvoiceValueInCurrency() != null)
                list.append(" — ").append(nz(w.getInvoiceCurrency())).append(' ')
                    .append(String.format("%,.2f", w.getInvoiceValueInCurrency()));
            list.append('\n');
        }
        String body = "Dear Sir/Madam,\n\n"
                + "Please find attached our invoices for " + month.format(MONTH) + " for your kind reference and further processing:\n\n"
                + list
                + "\nKindly acknowledge receipt of this mail.";
        String sig = fill(setting(KEY_SIGNATURE, DEFAULT_SIGNATURE), Map.of("{customer}", customer));
        return "<div style=\"font-family:Calibri,Segoe UI,Arial,sans-serif;font-size:11pt;color:#1f2937\">"
                + toHtml(body) + (sig.isBlank() ? "" : "<br><br>" + toHtml(sig)) + "</div>";
    }

    private long realSends(Long workOrderId) {
        return logRepository.findByWorkOrderIdOrderBySentAtDesc(workOrderId).stream()
                .filter(l -> "SENT".equals(l.getStatus()) && !l.isTestMode()).count();
    }

    // ── holidays ─────────────────────────────────────────────────────────

    /** The company holidays the accountant keeps on the Mail Template tab, one date per line. */
    public Set<LocalDate> holidays() {
        Set<LocalDate> out = new HashSet<>();
        Matcher m = HOLIDAY_DATE.matcher(setting(KEY_HOLIDAYS, ""));
        while (m.find()) {
            try {
                out.add(LocalDate.of(Integer.parseInt(m.group(3)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(1))));
            } catch (Exception ignored) { /* rejected when saved */ }
        }
        return out;
    }

    public boolean isWorkingDay(LocalDate d) {
        return d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY && !holidays().contains(d);
    }

    /** The first working day of the month after {@code month}: when that month's monthly mail goes. */
    public LocalDate monthlyDueDate(YearMonth month) {
        LocalDate d = month.plusMonths(1).atDay(1);
        while (!isWorkingDay(d)) d = d.plusDays(1);
        return d;
    }

    // ── dashboard ────────────────────────────────────────────────────────

    /** What the dashboard shows beside a DL's collection about its invoice mail. */
    public record MailState(String status, String detail) {}

    /**
     * SENT, DELIVERED, DELAYED or BOUNCED once a real mail went out; otherwise WAITING, FAILED,
     * MONTHLY or SENDING from the automatic mail, NOT_SENT for a collected DL nobody mailed, and
     * null while there is nothing to say yet. {@code logs} must be newest first.
     */
    public static MailState mailState(WorkOrder wo, List<InvoiceMailLog> logs, InvoiceAutoMail auto) {
        List<InvoiceMailLog> real = logs.stream().filter(l -> "SENT".equals(l.getStatus()) && !l.isTestMode()).toList();
        if (!real.isEmpty()) {
            InvoiceMailLog last = real.get(0);
            String d = delivery(real);
            String status = d == null || d.equals("PENDING") || d.equals("NO_BOUNCE") ? "SENT" : d;
            String detail = "Mailed " + last.getSentAt().format(STAMP) + " by " + nz(last.getSentBy())
                    + " to " + nz(last.getIntendedTo());
            String report = real.stream().map(InvoiceMailLog::getDeliveryDetail).filter(Objects::nonNull).findFirst().orElse(null);
            return new MailState(status, report == null ? detail : detail + " — " + report);
        }
        if (auto != null && !"SENT".equals(auto.getStatus())) return new MailState(auto.getStatus(), auto.getNote());
        if (isMonthlyCustomer(wo.getCustomerName()) && wo.getInvoiceStatus() == WorkOrder.StepStatus.DONE)
            return new MailState("MONTHLY", "Goes with the monthly invoices mail");
        if (wo.getCollectionStatus() == WorkOrder.StepStatus.DONE)
            return new MailState("NOT_SENT", "The invoice has not been mailed to the customer");
        return null;
    }

    private void deliver(WorkOrder wo, String subject, String bodyHtml, List<String> to, List<String> cc,
                         List<FileStorage> files, String who) {
        deliver(List.of(wo), subject, bodyHtml, to, cc, files, who);
    }

    /** Sends one mail; it is logged against each DL it carries invoices of. */
    private void deliver(List<WorkOrder> wos, String subject, String bodyHtml, List<String> to, List<String> cc,
                         List<FileStorage> files, String who) {
        List<String> realTo = to, realCc = cc;
        String realSubject = subject, realBody = bodyHtml;
        if (testMode) {
            // Colleagues' addresses are delivered so the team can test among themselves; anything
            // outside the company is held back, and the test inbox always gets a copy.
            List<String> testRecipients = union(internal(to), addresses(testTo));
            realTo = testRecipients;
            realCc = union(internal(cc), addresses(testCc)).stream()
                    .filter(a -> !testRecipients.contains(a)).toList();
            List<String> held = new ArrayList<>();
            to.stream().filter(a -> !isInternal(a)).forEach(held::add);
            cc.stream().filter(a -> !isInternal(a)).forEach(held::add);
            realSubject = "[TEST] " + subject;
            realBody = "<div style=\"border:2px dashed #d97706;background:#fffbeb;padding:8px 12px;margin-bottom:16px;"
                    + "font-family:Segoe UI,Arial,sans-serif;font-size:13px;color:#92400e\">"
                    + "<b>TEST MODE</b> — outside test mode this mail would go to:<br>"
                    + "To: " + esc(String.join(", ", to)) + "<br>"
                    + "CC: " + esc(cc.isEmpty() ? "(none)" : String.join(", ", cc))
                    + (held.isEmpty() ? "" : "<br>Held back (outside " + esc(internalDomain) + "): " + esc(String.join(", ", held)))
                    + "</div>" + bodyHtml;
        }

        String loggedSubject = realSubject;
        List<String> loggedTo = realTo, loggedCc = realCc;
        LocalDateTime at = LocalDateTime.now();
        java.util.function.Function<WorkOrder, InvoiceMailLog.InvoiceMailLogBuilder> entry = wo -> InvoiceMailLog.builder()
                .workOrderId(wo.getId()).woNumber(wo.getWoNumber()).invoiceNumber(wo.getInvoiceNumber())
                .customerName(wo.getCustomerName()).subject(cut(loggedSubject, 500))
                .toEmails(cut(String.join(", ", loggedTo), 1000)).ccEmails(cut(String.join(", ", loggedCc), 1000))
                .intendedTo(cut(String.join(", ", to), 1000)).intendedCc(cut(String.join(", ", cc), 1000))
                .attachments(cut(files.stream().map(FileStorage::getOriginalFileName).collect(Collectors.joining(", ")), 2000))
                .testMode(testMode).sentBy(who).sentAt(at);
        String dls = wos.stream().map(WorkOrder::getWoNumber).collect(Collectors.joining(", "));
        try {
            List<GraphMailClient.Attachment> att = new ArrayList<>();
            for (FileStorage f : files) {
                Path p = Paths.get(f.getFilePath());
                if (!Files.exists(p)) throw new BadRequestException(f.getOriginalFileName() + " is no longer on the server");
                att.add(new GraphMailClient.Attachment(f.getOriginalFileName(), Files.readAllBytes(p)));
            }
            String messageId = graph.send(realTo, realCc, realSubject, realBody, att, who);
            for (WorkOrder wo : wos)
                logRepository.save(entry.apply(wo).status("SENT").internetMessageId(messageId)
                        .deliveryStatus(testMode ? null : "PENDING").build());
            log.info("Invoice mail '{}' for {} sent to {} by {}{}", subject, dls, realTo, who,
                    testMode ? " (test mode)" : "");
        } catch (Exception e) {
            for (WorkOrder wo : wos)
                logRepository.save(entry.apply(wo).status("FAILED").error(cut(e.getMessage(), 2000)).build());
            log.warn("Invoice mail '{}' for {} failed: {}", subject, dls, e.getMessage());
            throw e instanceof BadRequestException be ? be : new BadRequestException("Mail not sent — " + e.getMessage());
        }
    }

    // ── contacts ─────────────────────────────────────────────────────────

    /** Every customer the tracker knows, with whatever addresses are saved for it. */
    public List<InvoiceMailDTO.Contact> contacts() {
        Map<String, CustomerMailContact> saved = contactMap();
        Map<String, String> bounced = recentBounces();
        TreeMap<String, String> names = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        customerRepository.findAllByOrderByNameAsc().forEach(c -> names.putIfAbsent(c.getName(), c.getName()));
        saved.values().forEach(c -> names.putIfAbsent(c.getCustomerName(), c.getCustomerName()));

        List<InvoiceMailDTO.Contact> out = new ArrayList<>();
        for (String name : names.values()) {
            CustomerMailContact c = contactFor(name, saved);
            String[] tally = customData.matchParty(name);
            List<String> bad = new ArrayList<>();
            for (String a : union(addresses(c.getToEmails()), addresses(c.getCcEmails())))
                if (bounced.containsKey(a)) bad.add(a + " — " + bounced.get(a));
            out.add(InvoiceMailDTO.Contact.builder()
                    .id(c.getId()).customerName(name)
                    .to(c.getToEmails()).cc(c.getCcEmails())
                    .sendSplit(splitCustomer(c)).mailPerSplit(splitCustomer(c))
                    .notes(c.getNotes())
                    .manualSender(nullIfBlank(c.getManualSender()))
                    .tallyName(tally == null ? null : tally[0])
                    .updatedAt(c.getUpdatedAt()).updatedBy(c.getUpdatedBy())
                    .saved(c.getId() != null)
                    .bounced(bad)
                    .build());
        }
        return out;
    }

    /**
     * Addresses whose latest report in the last 60 days is a bounce, with the reason. An address
     * that bounced once and has been delivered to since is fine again.
     */
    private Map<String, String> recentBounces() {
        Map<String, String> latest = new HashMap<>();
        LocalDateTime since = LocalDateTime.now().minusDays(60);
        for (InvoiceMailLog l : logRepository.findTop200ByOrderBySentAtDesc()) {   // newest first
            if (l.getDeliveryStatus() == null || l.getSentAt().isBefore(since)) continue;
            deliveryService.recipients(l).forEach((a, r) -> {
                if ("PENDING".equals(r.status())) return;
                latest.putIfAbsent(a, "BOUNCED".equals(r.status())
                        ? "bounced " + l.getSentAt().toLocalDate().format(DATE) + (r.detail() == null ? "" : ": " + r.detail())
                        : "");
            });
        }
        latest.values().removeIf(String::isEmpty);
        return latest;
    }

    public List<InvoiceMailDTO.ContactChange> contactHistory(String customerName) {
        return historyRepository.findByCustomerNameIgnoreCaseOrderByChangedAtDesc(customerName.strip()).stream()
                .map(h -> InvoiceMailDTO.ContactChange.builder()
                        .oldTo(h.getOldTo()).newTo(h.getNewTo()).oldCc(h.getOldCc()).newCc(h.getNewCc())
                        .otherChanges(h.getOtherChanges()).changedBy(h.getChangedBy()).changedAt(h.getChangedAt())
                        .build())
                .toList();
    }

    public InvoiceMailDTO.Contact saveContact(InvoiceMailDTO.Contact in, String username) {
        if (in.getCustomerName() == null || in.getCustomerName().isBlank())
            throw new BadRequestException("Customer name is required");
        List<String> to = addresses(in.getTo());
        List<String> cc = addresses(in.getCc());
        validate(to, "To");
        validate(cc, "CC");
        checkOwnDomain(to, "To");
        checkOwnDomain(cc, "CC");
        if (to.isEmpty() && !cc.isEmpty())
            throw new BadRequestException("Put at least one address in To; CC alone is not enough to send the invoice");
        cc = cc.stream().filter(a -> !to.contains(a)).toList();   // already in To
        String newTo = String.join(", ", to), newCc = String.join(", ", cc);
        if (newTo.length() > MAX_LIST || newCc.length() > MAX_LIST)
            throw new BadRequestException("Too many addresses — To and CC can each hold about " + MAX_LIST + " characters");
        String notes = in.getNotes() == null || in.getNotes().isBlank() ? null : cut(in.getNotes().strip(), 500);
        String who = fullName(username);

        CustomerMailContact c = contactRepository.findByCustomerNameIgnoreCase(in.getCustomerName().strip())
                .orElseGet(() -> CustomerMailContact.builder().customerName(in.getCustomerName().strip())
                        .sendSplit(splitByDefault(in.getCustomerName())).build());
        boolean split = in.isSendSplit(), perSplit = split;   // splits always go one per mail
        List<String> other = new ArrayList<>();
        if (c.getId() == null || c.isSendSplit() != split) other.add("split " + (split ? "on" : "off"));
        if (c.getId() == null ? perSplit : c.isMailPerSplit() != perSplit) other.add("one mail per split " + (perSplit ? "on" : "off"));
        if (!Objects.equals(nullIfBlank(c.getNotes()), notes)) other.add("notes: " + (notes == null ? "(cleared)" : notes));
        String manual = in.getManualSender() == null ? nullIfBlank(c.getManualSender())
                : nullIfBlank(cut(in.getManualSender().strip(), 100));
        if (!Objects.equals(nullIfBlank(c.getManualSender()), manual))
            other.add(manual == null ? "mailed by the tracker again" : "mailed by hand by " + manual);
        boolean addrChanged = !Objects.equals(nz(c.getToEmails()), newTo) || !Objects.equals(nz(c.getCcEmails()), newCc);
        if (c.getId() != null && !addrChanged && other.isEmpty())
            return contacts().stream().filter(x -> x.getCustomerName().equalsIgnoreCase(c.getCustomerName())).findFirst().orElse(null);

        historyRepository.save(CustomerMailContactHistory.builder()
                .customerName(c.getCustomerName())
                .oldTo(c.getToEmails()).newTo(newTo).oldCc(c.getCcEmails()).newCc(newCc)
                .otherChanges(other.isEmpty() ? null : cut(String.join("; ", other), 1000))
                .changedBy(who).changedAt(LocalDateTime.now())
                .build());
        c.setToEmails(newTo);
        c.setCcEmails(newCc);
        c.setSendSplit(split);
        c.setMailPerSplit(perSplit);
        c.setNotes(notes);
        c.setManualSender(manual);
        c.setUpdatedAt(LocalDateTime.now());
        c.setUpdatedBy(who);
        contactRepository.save(c);
        log.info("Invoice mail: contact for {} saved by {} — to [{}] cc [{}]", c.getCustomerName(), who, newTo, newCc);
        return contacts().stream().filter(x -> x.getCustomerName().equalsIgnoreCase(c.getCustomerName()))
                .findFirst().orElse(null);
    }

    // ── template ─────────────────────────────────────────────────────────

    public InvoiceMailDTO.Template template() {
        return InvoiceMailDTO.Template.builder()
                .body(setting(KEY_BODY, DEFAULT_BODY))
                .signature(setting(KEY_SIGNATURE, DEFAULT_SIGNATURE))
                .defaultCc(setting(KEY_DEFAULT_CC, ""))
                .holidays(setting(KEY_HOLIDAYS, ""))
                .monthlyNext(monthlyNext())
                .testMode(testMode).testTo(testTo).testCc(testCc).from(graph.from())
                .build();
    }

    public InvoiceMailDTO.Template saveTemplate(InvoiceMailDTO.Template t, String username) {
        validate(addresses(t.getDefaultCc()), "Default CC");
        checkOwnDomain(addresses(t.getDefaultCc()), "Always CC");
        String holidays = t.getHolidays() == null ? "" : t.getHolidays().strip();
        validateHolidays(holidays);
        String who = fullName(username);
        putSetting(KEY_BODY, t.getBody() == null || t.getBody().isBlank() ? DEFAULT_BODY : t.getBody(), who);
        putSetting(KEY_SIGNATURE, t.getSignature() == null ? "" : t.getSignature(), who);
        putSetting(KEY_DEFAULT_CC, normaliseList(t.getDefaultCc()), who);
        putSetting(KEY_HOLIDAYS, holidays, who);
        return template();
    }

    /** Every line must start with a real date, so a typo cannot silently drop a holiday. */
    private static void validateHolidays(String text) {
        for (String line : text.split("\\r?\\n")) {
            if (line.isBlank()) continue;
            Matcher m = HOLIDAY_DATE.matcher(line);
            boolean ok = m.find();
            if (ok) {
                try {
                    LocalDate.of(Integer.parseInt(m.group(3)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(1)));
                } catch (Exception e) {
                    ok = false;
                }
            }
            if (!ok) throw new BadRequestException("Holidays: \"" + line.strip() + "\" does not start with a date like 08-11-2026");
        }
    }

    /** When the current month's monthly mail is due, for the Mail Template tab. */
    private String monthlyNext() {
        YearMonth m = YearMonth.now();
        return m.format(MONTH) + " invoices of monthly customers (Trillium UK) go out on "
                + monthlyDueDate(m).format(DAY) + " at 10:00";
    }

    public List<InvoiceMailDTO.Log> recentLog() {
        return logRepository.findTop200ByOrderBySentAtDesc().stream().map(this::toLog).toList();
    }

    // ── helpers ──────────────────────────────────────────────────────────

    /**
     * Whether this DL goes out as split invoices. A split customer's invoice with only one PO is sent
     * as it is: splitting it would only produce the same invoice again with a -A suffix.
     */
    private boolean useSplit(WorkOrder wo, FileStorage pdf, List<FileStorage> splits, CustomerMailContact c) {
        if (!splitCustomer(c) || pdf == null) return false;
        if (splits.size() >= 2) return true;
        if (splits.size() == 1) return false;
        return poCounts.computeIfAbsent(pdf.getId(), k -> splitService.poCount(wo)) != 1;
    }

    private List<InvoiceMailDTO.Mail> defaultMails(FileStorage pdf, List<FileStorage> splits, CustomerMailContact c, boolean split) {
        if (pdf == null) return List.of();
        String subject = stripPdf(pdf.getOriginalFileName());
        if (split && !splits.isEmpty())   // one mail per split, its subject the split's file name, e.g. "INV 26220-A ..."
            return splits.stream().map(s -> new InvoiceMailDTO.Mail(stripPdf(s.getOriginalFileName()), List.of(s.getId()))).toList();
        if (split) return List.of();   // splits needed but not generated: nothing to default to
        return List.of(new InvoiceMailDTO.Mail(subject, List.of(pdf.getId())));
    }

    private String blocker(FileStorage pdf, List<FileStorage> splits, CustomerMailContact c, boolean split) {
        if (nullIfBlank(c.getManualSender()) != null)
            return "Accounts mails this customer by hand (" + c.getManualSender().strip() + ")";
        if (pdf == null) return "No invoice PDF is attached to this DL";
        if (split && splits.isEmpty()) return "This customer gets split invoices, and none have been generated yet";
        if (addresses(c.getToEmails()).isEmpty()) return "No customer email address saved";
        return null;
    }

    private String renderBody(WorkOrder wo, List<FileStorage> files) {
        String attachments = files.stream().map(f -> stripPdf(f.getOriginalFileName())).collect(Collectors.joining(", "));
        Map<String, String> vars = new LinkedHashMap<>();
        vars.put("{customer}", nz(wo.getCustomerName()));
        vars.put("{invoiceNo}", nz(wo.getInvoiceNumber()));
        vars.put("{invoiceDate}", wo.getInvoiceDate() == null ? "" : wo.getInvoiceDate().format(DATE));
        vars.put("{dlNo}", nz(wo.getWoNumber()));
        vars.put("{currency}", nz(wo.getInvoiceCurrency()));
        vars.put("{amount}", wo.getInvoiceValueInCurrency() == null ? "" : String.format("%,.2f", wo.getInvoiceValueInCurrency()));
        vars.put("{attachments}", attachments);
        vars.put("{subject}", files.isEmpty() ? "" : stripPdf(files.get(0).getOriginalFileName()));

        String body = fill(setting(KEY_BODY, DEFAULT_BODY), vars);
        String sig = fill(setting(KEY_SIGNATURE, DEFAULT_SIGNATURE), vars);
        return "<div style=\"font-family:Calibri,Segoe UI,Arial,sans-serif;font-size:11pt;color:#1f2937\">"
                + toHtml(body) + (sig.isBlank() ? "" : "<br><br>" + toHtml(sig)) + "</div>";
    }

    /** Plain text gets escaped and its line breaks kept; text that already looks like HTML is used as is. */
    private static String toHtml(String s) {
        String t = s.strip();
        if (t.startsWith("<")) return t;
        return esc(t).replace("\r\n", "\n").replace("\n", "<br>");
    }

    private static String fill(String template, Map<String, String> vars) {
        String out = template;
        for (Map.Entry<String, String> e : vars.entrySet()) out = out.replace(e.getKey(), e.getValue());
        return out;
    }

    private InvoiceMailDTO.Attachment attachment(FileStorage f, String kind) {
        long kb;
        try { kb = Files.size(Paths.get(f.getFilePath())) / 1024; } catch (Exception e) { kb = -1; }
        return InvoiceMailDTO.Attachment.builder()
                .fileId(f.getId()).name(f.getOriginalFileName()).kind(kind)
                .poNumber(f.getSplitPoNumber()).sizeKb(kb)
                .downloadUrl("/api/files/view/" + f.getId())
                .build();
    }

    /** The requested files, provided each is a live invoice or split on this DL. */
    private List<FileStorage> files(WorkOrder wo, List<Long> ids) {
        if (ids == null) return List.of();
        List<FileStorage> out = new ArrayList<>();
        for (Long fid : ids) {
            FileStorage f = fileStorageRepository.findById(fid)
                    .orElseThrow(() -> new BadRequestException("Attachment " + fid + " not found"));
            if (!f.getWorkOrder().getId().equals(wo.getId()) || f.isDeleted()
                    || (f.getFileType() != FileStorage.FileType.PDF && f.getFileType() != FileStorage.FileType.SPLIT))
                throw new BadRequestException(f.getOriginalFileName() + " is not an invoice of " + wo.getWoNumber());
            out.add(f);
        }
        return out;
    }

    private FileStorage invoicePdf(WorkOrder wo) {
        return fileStorageRepository.findTopActiveByWorkOrderIdAndFileType(wo.getId(), FileStorage.FileType.PDF).orElse(null);
    }

    private WorkOrder wo(Long id) {
        return workOrderRepository.findById(id).orElseThrow(() -> new ResourceNotFoundException("DL not found: " + id));
    }

    private Map<String, CustomerMailContact> contactMap() {
        Map<String, CustomerMailContact> m = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        contactRepository.findAll().forEach(c -> m.put(c.getCustomerName().strip(), c));
        return m;
    }

    /** The saved contact, or an unsaved one carrying the default split rule. */
    private CustomerMailContact contactFor(String customer, Map<String, CustomerMailContact> saved) {
        String name = customer == null ? "" : customer.strip();
        CustomerMailContact c = saved.get(name);
        if (c != null) return c;
        return CustomerMailContact.builder().customerName(name).sendSplit(splitByDefault(name)).build();
    }

    /** Only Sulzer companies get PO-wise split invoices; everyone else, Trillium USA included, the invoice itself. */
    static boolean splitByDefault(String customer) {
        return customer != null && customer.toLowerCase().contains("sulzer");
    }

    private static boolean splitCustomer(CustomerMailContact c) {
        return c.isSendSplit() && splitByDefault(c.getCustomerName());
    }

    /** Trillium UK gets one mail a month with all that month's invoices instead of a mail per DL. */
    public static boolean isMonthlyCustomer(String customer) {
        String n = customer == null ? "" : " " + customer.toLowerCase().replaceAll("[^a-z]+", " ") + " ";
        return n.contains(" trillium ") && (n.contains(" uk ") || n.contains(" united kingdom "));
    }

    private String mergeCc(String customerCc) {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        addresses(customerCc).forEach(a -> all.add(a.toLowerCase()));
        addresses(setting(KEY_DEFAULT_CC, "")).forEach(a -> all.add(a.toLowerCase()));
        return String.join(", ", all);
    }

    /**
     * The addresses in a list typed or pasted by the accountant, lower-cased and without repeats.
     * Separators may be commas, semicolons, spaces or new lines. A list pasted from Outlook, such as
     * {@code John Smith <john@x.com>; ap@x.com}, keeps the addresses and drops the display names.
     */
    static List<String> addresses(String s) {
        if (s == null || s.isBlank()) return List.of();
        String text = s.replace('\u00a0', ' ').replaceAll("(?i)mailto:", "");
        List<String> tokens = new ArrayList<>();
        if (text.contains("<")) {
            Matcher m = ANGLE.matcher(text);
            while (m.find()) tokens.add(m.group(1));
            text = ANGLE.matcher(text).replaceAll(" ");
            // What is left is display names plus any bare addresses.
            for (String t : text.split("[,;\\s]+")) if (t.contains("@")) tokens.add(t);
        } else {
            tokens.addAll(Arrays.asList(text.split("[,;\\s]+")));
        }
        return tokens.stream()
                .map(t -> t.strip().replaceAll("^[\"'(\\[]+|[\"')\\].]+$", ""))
                .filter(x -> !x.isEmpty())
                .map(String::toLowerCase)
                .distinct().toList();
    }

    private boolean isInternal(String address) {
        return address.toLowerCase().endsWith("@" + internalDomain.toLowerCase().strip());
    }

    private List<String> internal(List<String> addrs) {
        return addrs.stream().filter(this::isInternal).toList();
    }

    private static List<String> union(List<String> a, List<String> b) {
        LinkedHashSet<String> all = new LinkedHashSet<>();
        a.forEach(x -> all.add(x.toLowerCase()));
        b.forEach(x -> all.add(x.toLowerCase()));
        return new ArrayList<>(all);
    }

    private static String normaliseList(String s) { return String.join(", ", addresses(s)); }

    private static void validate(List<String> addrs, String field) {
        List<String> bad = addrs.stream().filter(a -> !EMAIL.matcher(a).matches()).toList();
        if (!bad.isEmpty()) throw new BadRequestException(field + ": not a valid email address — " + String.join(", ", bad));
        List<String> typo = addrs.stream().filter(a -> TYPO_TLD.matcher(a).find()).toList();
        if (!typo.isEmpty()) throw new BadRequestException(field + ": check the ending, did you mean .com? — " + String.join(", ", typo));
    }

    /**
     * Refuses an address whose domain is a slip of the company's own, such as ameyangineers.com for
     * ameyaengineers.com: such a mail bounces, and it went unnoticed on 18 customers once.
     */
    private void checkOwnDomain(List<String> addrs, String field) {
        String own = internalDomain.toLowerCase().strip();
        List<String> slips = addrs.stream().filter(a -> {
            String d = a.substring(a.indexOf('@') + 1).toLowerCase();
            return !d.equals(own) && editDistance(d, own) <= 2;
        }).toList();
        if (!slips.isEmpty())
            throw new BadRequestException(field + ": check the spelling, did you mean @" + own + "? — " + String.join(", ", slips));
    }

    private static int editDistance(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++)
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1));
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[b.length()];
    }

    private static String nullIfBlank(String s) { return s == null || s.isBlank() ? null : s; }

    private String setting(String key, String fallback) {
        return settings.findById(key).map(AppSetting::getValue).orElse(fallback);
    }

    private void putSetting(String key, String value, String who) {
        settings.save(AppSetting.builder().key(key).value(value).updatedAt(LocalDateTime.now()).updatedBy(who).build());
    }

    private String fullName(String username) {
        return userRepository.findByUsername(username).map(User::getFullName).orElse(username);
    }

    private InvoiceMailDTO.Log toLog(InvoiceMailLog l) {
        return InvoiceMailDTO.Log.builder()
                .id(l.getId()).workOrderId(l.getWorkOrderId()).woNumber(l.getWoNumber())
                .invoiceNumber(l.getInvoiceNumber()).customerName(l.getCustomerName()).subject(l.getSubject())
                .to(l.getToEmails()).cc(l.getCcEmails()).intendedTo(l.getIntendedTo()).intendedCc(l.getIntendedCc())
                .attachments(l.getAttachments()).status(l.getStatus()).testMode(l.isTestMode())
                .error(l.getError()).sentBy(l.getSentBy()).sentAt(l.getSentAt())
                .delivery(delivery(l))
                .deliveryDetail(l.getDeliveryDetail())
                .deliveryUpdatedAt(l.getDeliveryUpdatedAt())
                .recipients(l.getDeliveryStatus() == null ? List.of()
                        : deliveryService.recipients(l).entrySet().stream()
                            .map(e -> InvoiceMailDTO.RecipientStatus.builder().address(e.getKey())
                                    .status(e.getValue().status()).detail(e.getValue().detail()).at(e.getValue().at()).build())
                            .toList())
                .build();
    }

    /**
     * What to show for a mail's delivery: DELIVERED, BOUNCED, DELAYED, PENDING (report not in yet),
     * NO_BOUNCE (a day on and nothing came back, so it almost certainly arrived), or null for test
     * and failed sends and mails from before tracking.
     */
    private static String delivery(InvoiceMailLog l) {
        String s = l.getDeliveryStatus();
        if ("PENDING".equals(s) && l.getSentAt().isBefore(LocalDateTime.now().minus(NO_BOUNCE_AFTER))) return "NO_BOUNCE";
        return s;
    }

    /** The worst state across an invoice's real mails, newest mail first. */
    private static String delivery(List<InvoiceMailLog> sent) {
        String worst = null;
        for (InvoiceMailLog l : sent) {
            String d = delivery(l);
            if (d == null) continue;
            if (worst == null || deliveryRank(d) > deliveryRank(worst)) worst = d;
        }
        return worst;
    }

    private static int deliveryRank(String d) {
        return switch (d) {
            case "BOUNCED" -> 5;
            case "DELAYED" -> 4;
            case "PENDING" -> 3;
            case "NO_BOUNCE" -> 2;
            default -> 1;
        };
    }

    private static String stripPdf(String name) {
        return name == null ? "" : name.replaceFirst("(?i)\\.pdf$", "").strip();
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private static String nz(String s) { return s == null ? "" : s; }

    private static String cut(String s, int max) { return s == null || s.length() <= max ? s : s.substring(0, max); }
}
