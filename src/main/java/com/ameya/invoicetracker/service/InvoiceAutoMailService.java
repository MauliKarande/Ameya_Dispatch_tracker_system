package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.controller.NotificationController;
import com.ameya.invoicetracker.entity.AppSetting;
import com.ameya.invoicetracker.entity.InvoiceAutoMail;
import com.ameya.invoicetracker.entity.WorkOrder;
import com.ameya.invoicetracker.repository.AppSettingRepository;
import com.ameya.invoicetracker.repository.InvoiceAutoMailRepository;
import com.ameya.invoicetracker.repository.WorkOrderRepository;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Mails invoices without the accountant: a DL's invoice as soon as the store marks its collection
 * done, and the monthly customers' invoices of a month together on the first working day of the
 * next month at 10:00.
 *
 * Everything runs on one thread of its own, so the store's click is not held up by Outlook and no
 * two attempts can mail the same DL at once. A DL that could not be mailed (no address yet, splits
 * that cannot be generated, Outlook refusing) is tried again every 15 minutes until it goes or its
 * collection is reverted; the dashboard shows why it is waiting.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InvoiceAutoMailService {

    /** Published when a DL's collection is marked done or reverted. */
    public record CollectionChanged(Long workOrderId, boolean done) {}

    private static final String KEY_MONTHLY_DONE = "mail.monthly.done.";
    private static final LocalTime MONTHLY_AT = LocalTime.of(10, 0);
    /** RESEND is put in by IT to mail an already mailed DL again; it stays queued until it goes. */
    private static final Set<String> RETRY = Set.of("WAITING", "FAILED", "RESEND");

    private final InvoiceMailService mailService;
    private final InvoiceAutoMailRepository repository;
    private final WorkOrderRepository workOrderRepository;
    private final WorkOrderService workOrderService;
    private final AppSettingRepository settings;

    /** The first month whose invoices go out in a monthly mail; earlier months were mailed by hand. */
    @Value("${app.mail.monthly-from:2026-10}") private String monthlyFrom;

    private final ExecutorService runner = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "invoice-auto-mail");
        t.setDaemon(true);
        return t;
    });
    private volatile LocalDateTime nextMonthlyTry = LocalDateTime.MIN;

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCollectionChanged(CollectionChanged e) {
        runner.submit(() -> attempt(e.workOrderId()));
    }

    @Scheduled(fixedDelay = 15 * 60_000, initialDelay = 5 * 60_000)
    public void retry() {
        for (InvoiceAutoMail a : repository.findByStatusIn(RETRY)) {
            Long id = a.getWorkOrderId();
            runner.submit(() -> attempt(id));
        }
    }

    @Scheduled(fixedDelay = 10 * 60_000, initialDelay = 3 * 60_000)
    public void monthly() {
        YearMonth month = YearMonth.now().minusMonths(1);
        if (month.isBefore(YearMonth.parse(monthlyFrom)) || settings.existsById(KEY_MONTHLY_DONE + month)) return;
        LocalDateTime now = LocalDateTime.now();
        LocalDate today = now.toLocalDate();
        if (today.isBefore(mailService.monthlyDueDate(month)) || !mailService.isWorkingDay(today)
                || now.toLocalTime().isBefore(MONTHLY_AT) || now.isBefore(nextMonthlyTry)) return;
        // A batch that fails part-way is tried again an hour later; what went out is not resent.
        nextMonthlyTry = now.plusHours(1);
        runner.submit(() -> runMonthly(month));
    }

    private void runMonthly(YearMonth month) {
        String key = KEY_MONTHLY_DONE + month;
        if (settings.existsById(key)) return;
        try {
            String summary = mailService.sendMonthly(month);
            settings.save(AppSetting.builder().key(key).value(summary)
                    .updatedAt(LocalDateTime.now()).updatedBy(InvoiceMailService.AUTO).build());
            log.info("Monthly invoice mail for {}: {}", month, summary);
            NotificationController.broadcastWithData("INVOICE_MAIL", "Monthly invoice mail for " + month + " sent: " + summary, null);
        } catch (Exception e) {
            log.warn("Monthly invoice mail for {} incomplete, trying again in an hour: {}", month, e.getMessage());
        }
    }

    /** One try at mailing a collected DL; records the outcome for the dashboard. */
    private void attempt(Long id) {
        String before = repository.findById(id).map(InvoiceAutoMail::getStatus).orElse(null);
        String after;
        String note = null;
        try {
            WorkOrder wo = workOrderRepository.findById(id).orElse(null);
            if (wo == null || wo.getCollectionStatus() != WorkOrder.StepStatus.DONE) {
                if (before != null) repository.deleteById(id);
                return;
            }
            boolean resend = "RESEND".equals(before);
            InvoiceMailService.AutoResult r = mailService.autoSend(id, resend);
            after = resend && !"SENT".equals(r.status()) ? "RESEND" : r.status();
            note = r.note();
        } catch (Exception e) {
            log.warn("Auto invoice mail for DL id {} failed: {}", id, e.getMessage());
            after = "RESEND".equals(before) ? "RESEND" : "FAILED";
            note = e.getMessage();
        }
        if ("SENT".equals(after) || "ALREADY_SENT".equals(after)) {
            if (before != null) repository.deleteById(id);
            if ("ALREADY_SENT".equals(after)) return;
        } else {
            repository.save(InvoiceAutoMail.builder().workOrderId(id).status(after)
                    .note(note == null || note.length() <= 1000 ? note : note.substring(0, 1000))
                    .updatedAt(LocalDateTime.now()).build());
        }
        if (Objects.equals(before, after) && !"SENT".equals(after)) return;   // a retry that changed nothing
        try {
            var dto = workOrderService.getWorkOrderById(id);
            String what = switch (after) {
                case "SENT" -> "Invoice " + dto.getInvoiceNumber() + " mailed to " + dto.getCustomerName();
                case "MONTHLY" -> "Invoice " + dto.getInvoiceNumber() + " will go in " + dto.getCustomerName() + "'s monthly mail";
                default -> "Invoice mail for " + dto.getWoNumber() + " not sent — " + note;
            };
            NotificationController.broadcastWithData("INVOICE_MAIL", what, dto);
        } catch (Exception e) {
            log.debug("Could not notify about the invoice mail for DL id {}: {}", id, e.getMessage());
        }
    }

    @PreDestroy
    void shutdown() { runner.shutdownNow(); }
}
