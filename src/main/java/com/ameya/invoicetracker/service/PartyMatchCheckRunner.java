package com.ameya.invoicetracker.service;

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
 * Proves which Tally ledger a tracker customer name resolves to, and what folder name that
 * produces. The two Flowserve Brasil ledgers differ only in a suffix, so a wrong match is silent —
 * invoice 26238 went out addressed to Sao Caetano when the DL said Rio de Janeiro.
 *
 *   java -jar invoice-tracker-1.0.0.jar --server.port=0 --app.party-match-check=true
 */
@Component
@ConditionalOnProperty(name = "app.party-match-check", havingValue = "true")
@RequiredArgsConstructor
@Slf4j
public class PartyMatchCheckRunner implements ApplicationRunner {

    private final TallyCustomDataService customData;
    private final ConfigurableApplicationContext context;

    private static final String RIO = "FLOWSERVE DO BRASIL LTDA (TAX ID 33.273.681/0001-10)";
    private static final String SAO = "FLOWSERVE DO BRASIL LTD";

    private int failures = 0;

    @Override
    public void run(ApplicationArguments args) {
        expect("Flowserve do Brasil LTDA Rio de Janeiro", RIO, "RIO DE JANEIRO");
        expect("flowserve do brasil ltda rio de janeiro", RIO, "RIO DE JANEIRO");
        expect("FLOWSERVE DO BRASIL LTDA RIO DE JANEIRO", RIO, "RIO DE JANEIRO");
        expect("Flowserve do Brasil LTDA Sao Caetano do Sul", SAO, "SAO PAULO");
        expect("Flowserve do Brasil LTD", SAO, "SAO PAULO");
        expect("SULZER PUMPS (US) INC", "SULZER PUMP SERVICES (US) INC", "NEW YORK");

        // Neighbours that must not be disturbed by the new keys
        expect("FLOWSERVE PTE LTD. - Singapore", "FLOWSERVE PTE LTD. - Singapore", null);
        expect("FLOWSERVE CORPORATION (FCD) SPRINGVILLE OPERATION",
                "FLOWSERVE CORPORATION (FCD) SPRINGVILLE OPERATION", null);
        expect("TRILLIUM FLOW TECHNOLOGIES UK", "TRILLIUM FLOW TECHNOLOGIES UK", null);
        expect("SULZER LEEDS PMC - UK", "SULZER LEEDS PMC - UK", null);

        log.info(failures == 0 ? "All party checks passed" : failures + " party check(s) FAILED");
        System.exit(SpringApplication.exit(context, () -> 0) == 0 ? (failures == 0 ? 0 : 1) : 3);
    }

    private void expect(String customerName, String wantTally, String wantPortOfDischarge) {
        String[] m = customData.matchParty(customerName);
        String got = m == null ? "(no match)" : m[0];
        boolean ok = wantTally.equals(got);
        if (!ok) failures++;
        log.info(String.format("  %-4s %-48s -> %s", ok ? "ok" : "FAIL", customerName, got));

        if (wantPortOfDischarge != null && m != null) {
            Map<String, String> exp = customData.getExportDetails(m[0], "AIR");
            String port = exp == null ? "(none)" : String.valueOf(exp.get("port_discharge"));
            boolean pok = wantPortOfDischarge.equalsIgnoreCase(port);
            if (!pok) failures++;
            log.info(String.format("  %-4s %-48s -> port of discharge %s", pok ? "ok" : "FAIL", "", port));
        }
        if (m != null) {
            String override = customData.folderPartyName(m[0]);
            String folderParty = override != null ? override : m[0].toUpperCase();
            String folder = "INV 26238 " + folderParty.replaceAll("[\\\\/:*?\"<>|]", "_") + " AIR";
            log.info(String.format("       %-48s -> folder %s (%d chars)", "", folder, folder.length()));
        }
    }
}
