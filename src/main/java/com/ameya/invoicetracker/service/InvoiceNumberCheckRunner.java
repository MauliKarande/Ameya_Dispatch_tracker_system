package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.repository.WorkOrderRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Exercises the duplicate invoice number check against the real data, so its behaviour can be seen
 * rather than assumed.
 *
 *   java -jar invoice-tracker-1.0.0.jar --server.port=0 --app.invoice-number-check=true
 */
@Component
@ConditionalOnProperty(name = "app.invoice-number-check", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class InvoiceNumberCheckRunner implements ApplicationRunner {

    private final WorkOrderService workOrderService;
    private final WorkOrderRepository workOrderRepository;
    private final ConfigurableApplicationContext context;

    @Override
    public void run(ApplicationArguments args) {
        check("26224", null,  "a free-standing check of a number in use");
        workOrderRepository.findByWoNumber("DL-2026-0214").ifPresent(wo ->
            check("26224", wo.getId(), "DL-2026-0214 trying the number that Tally rejected"));
        workOrderRepository.findByWoNumber("DL-2026-0211").ifPresent(wo ->
            check("26224", wo.getId(), "DL-2026-0211 re-saving its own number"));
        workOrderRepository.findByWoNumber("DL-2026-0106").ifPresent(wo ->
            check("26129", wo.getId(), "DL-2026-0106 keeping the duplicate it already had"));
        check("99999", null, "a number nobody holds");
        check("  26224  ", null, "the same number with stray spaces");
        check("", null, "an empty number");

        System.exit(SpringApplication.exit(context, () -> 0));
    }

    private void check(String number, Long excludeId, String what) {
        Map<String, Object> r = workOrderService.invoiceNumberInUse(number, excludeId);
        log.info(String.format("  %-56s -> inUse=%-5s %s", what, r.get("inUse"),
                r.get("message") == null ? "" : "| " + r.get("message")));
    }
}
