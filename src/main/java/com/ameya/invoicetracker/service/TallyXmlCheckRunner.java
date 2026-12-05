package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.TallyCreateRequest;
import com.ameya.invoicetracker.dto.TallyPartDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Builds one invoice XML without sending it, so the template and its arguments can be checked after
 * a field is added. A mismatch there is a runtime fault, not a compile one, and would break every
 * send — so it is worth proving before the change goes anywhere near Tally.
 *
 *   java -jar invoice-tracker-1.0.0.jar --server.port=0 --app.tally-xml-check=true
 */
@Component
@ConditionalOnProperty(name = "app.tally-xml-check", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class TallyXmlCheckRunner implements ApplicationRunner {

    private final TallyInvoiceService tallyService;
    private final ConfigurableApplicationContext context;

    @Override
    public void run(ApplicationArguments args) {
        int exit = 0;
        try {
            TallyPartDTO part = new TallyPartDTO();
            part.setRow(1);
            part.setPartNo("TEST-PART-1");
            part.setQty(1);
            part.setAmount(100.0);
            part.setRatePc(100.0);
            part.setPoNo("PO-TEST-1");
            part.setPoSrNo("10");

            TallyCreateRequest req = new TallyCreateRequest();
            req.setParts(List.of(part));
            req.setVoucherNumber("99999");
            req.setVoucherDate("20261014");
            req.setPartyTally("SULZER LEEDS PMC - UK");
            req.setPartyCountry("UNITED KINGDOM");
            req.setCurrency("POUND");
            req.setExchangeRate(125.98);
            req.setAirSea("AIR");
            req.setTerms("EX-WORKS PUNE");
            req.setPortLoading("MUMBAI");
            req.setPortDischarge("MANCHESTER");
            req.setFinalDest("UNITED KINGDOM");
            req.setCountryDest("UNITED KINGDOM");
            req.setBuyerName("SULZER PUMPS (UK) LTD.");
            req.setBuyerAddress("");
            req.setNetWeight("10");
            req.setGrossWeight("12");
            req.setBoxSize("10X10X10");
            req.setBoxType("WOODEN BOX");

            Method build = TallyInvoiceService.class.getDeclaredMethod(
                    "buildXml", List.class, TallyCreateRequest.class, List.class, String.class);
            build.setAccessible(true);
            String xml = (String) build.invoke(tallyService, req.getParts(), req,
                    List.of("SULZER LEEDS PMC - UK MANOR MILL LANE LEEDS,",
                            "WEST YORKSHIRE LS11 8BR, UNITED KINGDOM."),
                    "SULZER LEEDS PMC - UK");

            log.info("XML built: {} characters", xml.length());
            report(xml, "PROFINVBUYNAMESTO", "buyer name field");
            report(xml, "INDEX=\"8018\"", "index 8018");
            report(xml, "SULZER PUMPS (UK) LTD.", "the buyer name value");
            report(xml, "PROFINVBUYADDSTO", "buyer address field (unchanged)");
            report(xml, "PROFINVCONGNAMESTO", "consignee name field (unchanged)");
            report(xml, "<VOUCHERNUMBER>99999</VOUCHERNUMBER>", "voucher number in its place");
            if (xml.contains("%s")) { log.error("  !! an unfilled placeholder remains in the XML"); exit = 1; }
        } catch (Exception e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log.error("XML build FAILED: {}", cause.toString());
            exit = 2;
        }
        System.exit(SpringApplication.exit(context, () -> 0) == 0 ? exit : 3);
    }

    private void report(String xml, String needle, String what) {
        log.info(String.format("  %-8s %s", xml.contains(needle) ? "ok" : "MISSING", what));
    }
}
