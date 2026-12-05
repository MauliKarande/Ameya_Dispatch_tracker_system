package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.InvoiceMailDTO;
import com.ameya.invoicetracker.entity.InvoiceMailSchedule;
import com.ameya.invoicetracker.entity.User;
import com.ameya.invoicetracker.exception.BadRequestException;
import com.ameya.invoicetracker.exception.ResourceNotFoundException;
import com.ameya.invoicetracker.repository.InvoiceMailScheduleRepository;
import com.ameya.invoicetracker.repository.UserRepository;
import com.ameya.invoicetracker.repository.WorkOrderRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Collectors;

/**
 * Sends a batch of invoice mails at a date and time the accountant picks.
 *
 * Due schedules are picked up once a minute. A schedule that fell due while the server was down
 * runs as soon as it is back. Batches run on their own thread: Spring's scheduler has a single
 * thread, and a long batch there would hold up the live notifications.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class InvoiceMailScheduleService {

    private final InvoiceMailScheduleRepository repository;
    private final InvoiceMailService mailService;
    private final GraphMailClient graph;
    private final WorkOrderRepository workOrderRepository;
    private final UserRepository userRepository;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final ExecutorService runner = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "invoice-mail-schedule");
        t.setDaemon(true);
        return t;
    });

    public InvoiceMailDTO.Schedule create(InvoiceMailDTO.ScheduleRequest req, String username) {
        if (req.getRunAt() == null) throw new BadRequestException("Choose the date and time to send");
        if (req.getRunAt().isBefore(LocalDateTime.now().minusMinutes(1)))
            throw new BadRequestException("That date and time has already passed");
        String mode = "ALL_READY".equals(req.getMode()) ? "ALL_READY" : "SELECTED";
        InvoiceMailSchedule.InvoiceMailScheduleBuilder b = InvoiceMailSchedule.builder()
                .runAt(req.getRunAt()).mode(mode).status("SCHEDULED")
                .note(req.getNote() == null || req.getNote().isBlank() ? null : req.getNote().strip())
                .createdBy(username)
                .createdByName(userRepository.findByUsername(username).map(User::getFullName).orElse(username))
                .createdAt(LocalDateTime.now());
        if (mode.equals("SELECTED")) {
            if (req.getWorkOrderIds() == null || req.getWorkOrderIds().isEmpty())
                throw new BadRequestException("Select the invoices to send, or choose \"all ready invoices\"");
            b.workOrderIds(req.getWorkOrderIds().stream().distinct().map(String::valueOf).collect(Collectors.joining(",")));
        } else {
            if (req.getFrom() == null || req.getTo() == null || req.getFrom().isAfter(req.getTo()))
                throw new BadRequestException("Choose the invoice date range to include");
            b.fromDate(req.getFrom()).toDate(req.getTo());
        }
        InvoiceMailSchedule s = repository.save(b.build());
        log.info("Invoice mail batch #{} scheduled for {} by {}", s.getId(), s.getRunAt(), username);
        return toDto(s);
    }

    public List<InvoiceMailDTO.Schedule> list() {
        return repository.findTop100ByOrderByRunAtDesc().stream().map(this::toDto).toList();
    }

    public void cancel(Long id) {
        InvoiceMailSchedule s = repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Schedule not found: " + id));
        if (!"SCHEDULED".equals(s.getStatus()))
            throw new BadRequestException("Only a schedule that has not started can be cancelled");
        s.setStatus("CANCELLED");
        repository.save(s);
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
    public void pickUpDue() {
        for (InvoiceMailSchedule s : repository.findByStatusAndRunAtLessThanEqualOrderByRunAtAsc("SCHEDULED", LocalDateTime.now())) {
            s.setStatus("RUNNING");
            s.setStartedAt(LocalDateTime.now());
            repository.save(s);
            runner.submit(() -> run(s.getId()));
        }
    }

    /**
     * Keeps the mailbox sign-in alive. Microsoft drops a sign-in that goes unused for 90 days;
     * renewing it daily means a quiet month never disconnects the mailbox.
     */
    @Scheduled(cron = "0 15 3 * * *")
    public void keepMailboxAlive() {
        graph.keepAlive();
    }

    private void run(Long id) {
        InvoiceMailSchedule s = repository.findById(id).orElse(null);
        if (s == null) return;
        try {
            List<Long> ids = s.getMode().equals("SELECTED") ? parseIds(s.getWorkOrderIds())
                    : mailService.queue(s.getFromDate(), s.getToDate()).stream()
                        .filter(r -> r.getSentCount() == 0 && r.getBlocker() == null)
                        .map(InvoiceMailDTO.Row::getWorkOrderId).toList();
            List<InvoiceMailDTO.Result> results = ids.isEmpty() ? List.of() : mailService.sendDefaults(ids, s.getCreatedBy());
            long ok = results.stream().filter(InvoiceMailDTO.Result::isOk).count();
            int mails = results.stream().mapToInt(InvoiceMailDTO.Result::getMailsSent).sum();
            s.setSummary(ids.isEmpty() ? "Nothing was ready to send"
                    : ok + " of " + results.size() + " invoice(s) mailed (" + mails + " mail(s)), "
                      + (results.size() - ok) + " skipped or failed");
            s.setResultJson(mapper.writeValueAsString(results));
            s.setStatus("DONE");
        } catch (Exception e) {
            log.error("Invoice mail batch #{} failed: {}", id, e.getMessage(), e);
            s.setSummary("Batch failed — " + e.getMessage());
            s.setStatus("FAILED");
        }
        s.setFinishedAt(LocalDateTime.now());
        repository.save(s);
        log.info("Invoice mail batch #{}: {}", id, s.getSummary());
    }

    private InvoiceMailDTO.Schedule toDto(InvoiceMailSchedule s) {
        List<Long> ids = parseIds(s.getWorkOrderIds());
        List<String> invoices = ids.isEmpty() ? List.of() : workOrderRepository.findAllById(ids).stream()
                .map(w -> (w.getInvoiceNumber() == null ? w.getWoNumber() : w.getInvoiceNumber()) + " " + w.getCustomerName())
                .toList();
        List<InvoiceMailDTO.Result> results = List.of();
        if (s.getResultJson() != null) {
            try { results = mapper.readValue(s.getResultJson(), new TypeReference<>() {}); }
            catch (Exception ignored) { /* summary still says what happened */ }
        }
        return InvoiceMailDTO.Schedule.builder()
                .id(s.getId()).runAt(s.getRunAt()).mode(s.getMode())
                .invoiceCount(ids.size()).invoices(invoices)
                .from(s.getFromDate()).to(s.getToDate())
                .status(s.getStatus()).note(s.getNote())
                .createdBy(s.getCreatedByName()).createdAt(s.getCreatedAt())
                .startedAt(s.getStartedAt()).finishedAt(s.getFinishedAt())
                .summary(s.getSummary()).results(results)
                .build();
    }

    private static List<Long> parseIds(String csv) {
        if (csv == null || csv.isBlank()) return List.of();
        return Arrays.stream(csv.split(",")).map(String::strip).filter(x -> !x.isEmpty()).map(Long::valueOf).toList();
    }

    @PreDestroy
    void shutdown() { runner.shutdownNow(); }
}
