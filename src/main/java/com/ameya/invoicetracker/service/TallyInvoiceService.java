package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.TallyCreateRequest;
import com.ameya.invoicetracker.dto.TallyPartDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class TallyInvoiceService {

    // Built from the codepoint at runtime rather than embedded as a source literal:
    // javac was reading this .java file with the wrong platform encoding and silently
    // corrupting the literal Rupee sign into "?", which broke Tally's amount-string
    // parsing (it requires this exact symbol) and caused it to silently drop every
    // RATE/AMOUNT tag containing it.
    private static final String RS = new String(Character.toChars(0x20B9));
    // Same reasoning as RS: Tally's Euro currency master is configured with the actual
    // "€" symbol (unlike Dollar/Pound, whose masters use plain text "DOLLAR"/"POUND"),
    // so the Euro sign must reach Tally intact too — built at runtime for the same reason.
    private static final String ES = new String(Character.toChars(0x20AC));
    // Sent on the wire in place of the raw ES character. Confirmed live: even with ES
    // correctly UTF-8 end-to-end (verified via diagnostic logging), Tally's HTTP-XML
    // listener displayed EX Currency as mojibake ("â¬"), meaning it decodes incoming
    // bytes using a single-byte Windows codepage rather than honoring UTF-8. "&#8364;"
    // is a pure-ASCII XML numeric character reference — identical bytes under any
    // single-byte codepage — so any XML-compliant parser resolves it to the correct
    // U+20AC codepoint at parse time, before Tally's codepage assumption ever applies.
    private static final String EURO_ENTITY = "&#8364;";

    @Value("${app.tally.url:http://localhost:9000}")
    private String tallyUrl;

    @Value("${app.tally.company-name:AMEYA PRECISION ENGINEERS LIMITED  26-27}")
    private String companyName;

    @Value("${app.tally.sales-ledger:EXPORT LUT BOND}")
    private String salesLedger;

    private final TallyCustomDataService customData;

    // ── Resolve effective Tally URL (per-request override or configured default) ──
    private String resolveTallyUrl(String override) {
        if (override == null || override.isBlank()) return tallyUrl;
        String addr = override.strip();
        return addr.matches("(?i)^https?://.*") ? addr : "http://" + addr;
    }

    // ── Send XML to Tally ─────────────────────────────────────────────────
    public String sendToTally(TallyCreateRequest req) {
        List<TallyPartDTO> parts = req.getParts();
        if (parts == null || parts.isEmpty()) return "ERROR: No parts in request";

        Map<String, Object> addr = customData.getAddress(req.getPartyTally());
        @SuppressWarnings("unchecked")
        List<String> addrLines = addr != null ? (List<String>) addr.get("address_lines") : List.of();
        String mailingName = addr != null ? (String) addr.getOrDefault("mailing_name", req.getPartyTally()) : req.getPartyTally();

        // No saved address on file (e.g. a party never manually added to ameya_custom_data.json) —
        // fetch it live from Tally's own ledger master, same as the Python script did, so the
        // Buyer/Consignee address still reaches Tally instead of going out blank.
        if (addrLines == null || addrLines.isEmpty()) {
            Map<String, Object> live = fetchLedgerAddressFromTally(req.getPartyTally(), req.getTallyServer());
            if (live != null) {
                @SuppressWarnings("unchecked")
                List<String> liveLines = (List<String>) live.get("address_lines");
                if (liveLines != null && !liveLines.isEmpty()) {
                    addrLines = liveLines;
                    mailingName = (String) live.getOrDefault("mailing_name", mailingName);
                    customData.cacheAddress(req.getPartyTally(), mailingName, addrLines,
                            (String) live.getOrDefault("country", ""));
                }
            }
        }

        String xml = buildXml(parts, req, addrLines, mailingName);
        String url = resolveTallyUrl(req.getTallyServer());
        log.info("Sending invoice XML to Tally at {} for party={} voucher={}", url, req.getPartyTally(), req.getVoucherNumber());
        log.info("RS constant diagnostic: codePoint=U+{} utf8ByteLen={}",
                Integer.toHexString(RS.codePointAt(0)).toUpperCase(),
                RS.getBytes(StandardCharsets.UTF_8).length);
        log.info("Full outgoing XML:\n{}", xml);

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(15)).build();
            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/xml; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(xml, StandardCharsets.UTF_8))
                    .timeout(Duration.ofSeconds(30)).build();
            String body = tallyText(client.send(httpReq, HttpResponse.BodyHandlers.ofByteArray()));
            log.info("Tally response: {}", body.length() > 200 ? body.substring(0, 200) : body);
            // Save last voucher number on success
            if (body.contains("<CREATED>1</CREATED>") || body.contains("<ALTERED>1</ALTERED>")) {
                customData.saveLastVoucherNo(req.getVoucherNumber());
            }
            return body;
        } catch (Exception e) {
            log.error("Tally connection error: {}", e.getMessage());
            return "ERROR: " + e.getMessage();
        }
    }

    // ── Fetch a party ledger's address live from Tally (mirrors Python's fetch_ledger_address) ──
    // Used as a fallback when ameya_custom_data.json has no saved address for the party, so
    // long-standing Tally customers whose address only lives in the Tally ledger master
    // (never manually re-entered into our JSON store) still get it sent on the voucher.
    public Map<String, Object> fetchLedgerAddressFromTally(String partyName, String tallyServerOverride) {
        String url = resolveTallyUrl(tallyServerOverride);
        try {
            String xml = String.format("""
                    <ENVELOPE>
                     <HEADER>
                      <VERSION>1</VERSION>
                      <TALLYREQUEST>EXPORT</TALLYREQUEST>
                      <TYPE>COLLECTION</TYPE>
                      <ID>AddrLookup</ID>
                     </HEADER>
                     <BODY>
                      <DESC>
                       <STATICVARIABLES>
                        <SVCURRENTCOMPANY>%s</SVCURRENTCOMPANY>
                        <SVEXPORTFORMAT>$$SysName:XML</SVEXPORTFORMAT>
                       </STATICVARIABLES>
                       <TDL>
                        <TDLMESSAGE>
                         <COLLECTION NAME="AddrLookup" ISMODIFY="No">
                          <TYPE>Ledger</TYPE>
                          <FILTER>AddrFilter</FILTER>
                          <FETCH>NAME, MAILINGNAME, ADDRESS, PINCODE, COUNTRYOFRESIDENCE, LEDSTATENAME, GSTREGISTRATIONNUMBER</FETCH>
                         </COLLECTION>
                         <SYSTEM TYPE="Formulae" NAME="AddrFilter">$Name = "%s"</SYSTEM>
                        </TDLMESSAGE>
                       </TDL>
                      </DESC>
                     </BODY>
                    </ENVELOPE>""", escXml(companyName), escXml(partyName));

            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", "application/xml; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(xml, StandardCharsets.UTF_8))
                    .timeout(Duration.ofSeconds(15)).build();
            String body = tallyText(client.send(httpReq, HttpResponse.BodyHandlers.ofByteArray()));
            Map<String, Object> result = parseLedgerAddressXml(body, partyName);
            if (result != null) log.info("Fetched live ledger address from Tally for '{}'", partyName);
            else log.warn("No ledger address found in Tally for '{}'", partyName);
            return result;
        } catch (Exception e) {
            log.warn("Ledger address fetch failed for '{}': {}", partyName, e.getMessage());
            return null;
        }
    }

    private Map<String, Object> parseLedgerAddressXml(String xml, String partyName) {
        if (xml == null || xml.isBlank()) return null;
        String norm = normaliseForMatch(partyName);
        // [^>]*? (lazy) + a required \s before NAME= keeps this from matching RESERVEDNAME=""
        // (its trailing "NAME=" would otherwise win under greedy backtracking since RESERVEDNAME
        // contains "NAME" as a substring).
        Matcher ledgerMatcher = Pattern.compile(
                "<LEDGER[^>]*?\\sNAME=\"([^\"]*)\"[^>]*>(.*?)</LEDGER>",
                Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(xml);
        while (ledgerMatcher.find()) {
            if (!normaliseForMatch(ledgerMatcher.group(1)).equals(norm)) continue;
            String block = ledgerMatcher.group(2);

            List<String> addressLines = new ArrayList<>();
            Matcher addrListM = Pattern.compile("<ADDRESS\\.LIST[^>]*>(.*?)</ADDRESS\\.LIST>", Pattern.DOTALL).matcher(block);
            String addrSource = addrListM.find() ? addrListM.group(1) : block;
            Matcher lineM = Pattern.compile("<ADDRESS[^>]*>(.*?)</ADDRESS>", Pattern.DOTALL).matcher(addrSource);
            while (lineM.find()) {
                // Tally sometimes packs a CR/LF pair inside a single <ADDRESS> entry —
                // split those back out into separate lines.
                String raw = unescapeXml(lineM.group(1));
                for (String part : raw.split("\\r?\\n")) {
                    String line = part.strip();
                    if (!line.isEmpty()) addressLines.add(line);
                }
            }

            String mailingName = firstTagValue(block, "MAILINGNAME");
            if (mailingName.isEmpty()) mailingName = firstTagValue(block, "LEDMAILINGNAME");
            String gstin = firstTagValue(block, "GSTREGISTRATIONNUMBER");
            String country = firstTagValue(block, "COUNTRYOFRESIDENCE");
            if (country.isEmpty()) country = firstTagValue(block, "COUNTRYNAME");
            String pincode = firstTagValue(block, "PINCODE");
            String state = firstTagValue(block, "LEDSTATENAME");
            if (state.isEmpty()) state = firstTagValue(block, "STATENAME");

            if (addressLines.isEmpty() && mailingName.isEmpty() && gstin.isEmpty()) return null;

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("mailing_name", !mailingName.isEmpty() ? mailingName : partyName);
            result.put("address_lines", addressLines);
            result.put("country", country);
            result.put("pincode", pincode);
            result.put("state", state);
            result.put("gstin", gstin);
            return result;
        }
        return null;
    }

    private String firstTagValue(String block, String tag) {
        Matcher m = Pattern.compile("<" + tag + "[^>]*>(.*?)</" + tag + ">", Pattern.DOTALL).matcher(block);
        return m.find() ? unescapeXml(m.group(1)).strip() : "";
    }

    private static String unescapeXml(String s) {
        if (s == null) return "";
        return s.replace("&#13;", "\r").replace("&#10;", "\n")
                .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&apos;", "'");
    }

    private static String normaliseForMatch(String s) {
        return s == null ? "" : s.toLowerCase().replaceAll("[^a-z0-9]", "");
    }

    // ── Compute invoice totals (currency/rate/amounts) for persistence ───
    // Mirrors the tf/ex/ti computation inside buildXml() without touching it,
    // so the proven XML-generation path stays untouched.
    public record InvoiceTotals(String currency, double exchangeRate, double totalForeign, double totalInr) {}

    public InvoiceTotals computeTotals(TallyCreateRequest req) {
        double ex = req.getExchangeRate() > 0 ? req.getExchangeRate() : 1.0;
        String rawCurr = req.getCurrency() != null ? req.getCurrency().strip() : "DOLLAR";
        double tf = req.getParts().stream().mapToDouble(TallyPartDTO::getAmount).sum();
        tf = round2(tf);
        double ti = round2(tf * ex);
        return new InvoiceTotals(rawCurr, ex, tf, ti);
    }

    // ── Ping Tally server ─────────────────────────────────────────────────
    public Map<String, String> pingTally(String tallyServerOverride) {
        String url = resolveTallyUrl(tallyServerOverride);
        Map<String, String> result = new LinkedHashMap<>();
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5)).build();
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET()
                    .timeout(Duration.ofSeconds(5)).build();
            client.send(req, HttpResponse.BodyHandlers.ofString());
            result.put("status", "UP");
        } catch (Exception e) {
            result.put("status", "DOWN");
            result.put("error", e.getMessage());
        }
        return result;
    }

    // ── Check part numbers against Tally stock items ─────────────────────
    /**
     * Checks each part number individually using Tally's object-level "Stock Item"
     * HTTP API query — one request per part. This mirrors the Python V8 ODBC approach
     * (check_part_availability_odbc) without needing a JDBC-ODBC bridge.
     * Per-part queries are fast and do NOT hang Tally like a bulk "List of Accounts" dump.
     */
    public Map<String, Object> checkPartsInTally(List<String> partNumbers, String tallyServerOverride) {
        String url = resolveTallyUrl(tallyServerOverride);
        List<Map<String, String>> results = new ArrayList<>();
        List<String> found    = new ArrayList<>();
        List<String> notFound = new ArrayList<>();

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build();

        for (String partNo : partNumbers) {
            Map<String, String> partResult = new LinkedHashMap<>();
            partResult.put("partNo", partNo);
            try {
                String xml = String.format("""
                        <ENVELOPE>
                         <HEADER><TALLYREQUEST>Export Data</TALLYREQUEST></HEADER>
                         <BODY><EXPORTDATA>
                          <REQUESTDESC>
                           <REPORTNAME>Stock Item</REPORTNAME>
                           <STATICVARIABLES>
                            <SVCURRENTCOMPANY>%s</SVCURRENTCOMPANY>
                            <SVEXPORTFORMAT>$$SysName:XML</SVEXPORTFORMAT>
                            <STOCKITEMNAME>%s</STOCKITEMNAME>
                           </STATICVARIABLES>
                          </REQUESTDESC>
                         </EXPORTDATA></BODY>
                        </ENVELOPE>""", escXml(companyName), escXml(partNo));

                HttpRequest httpReq = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .header("Content-Type", "application/xml; charset=UTF-8")
                        .POST(HttpRequest.BodyPublishers.ofString(xml, StandardCharsets.UTF_8))
                        .timeout(Duration.ofSeconds(15)).build();
                String body = tallyText(client.send(httpReq, HttpResponse.BodyHandlers.ofByteArray()));

                boolean exists     = stockItemExistsInResponse(body, partNo);
                String  closingQty = parseClosingBalance(body);

                partResult.put("available", String.valueOf(exists));
                partResult.put("qty", closingQty);
                if (exists) found.add(partNo); else notFound.add(partNo);
                log.debug("Stock check '{}': exists={} qty={}", partNo, exists, closingQty);
            } catch (Exception e) {
                log.warn("Stock check failed for '{}': {}", partNo, e.getMessage());
                partResult.put("available", "false");
                partResult.put("qty", "0");
                partResult.put("error", e.getMessage());
                notFound.add(partNo);
            }
            results.add(partResult);
        }

        log.info("Tally stock check: {}/{} parts found", found.size(), partNumbers.size());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("found",        found);
        result.put("notFound",     notFound);
        result.put("results",      results);
        result.put("totalChecked", partNumbers.size());
        return result;
    }

    private boolean stockItemExistsInResponse(String response, String itemName) {
        if (response == null || response.isBlank()) return false;
        String lower = response.toLowerCase();
        String item  = itemName.toLowerCase();
        // Tally returns an essentially empty envelope when item is not found
        if (!lower.contains(item)) return false;
        return lower.contains("<name>") || lower.contains("closingbalance")
                || lower.contains("stockitem") || lower.contains("<closingqty");
    }

    private String parseClosingBalance(String response) {
        if (response == null) return "0";
        Matcher m = Pattern.compile(
                "<CLOSINGBALANCE[^>]*>\\s*([\\d.,\\-]+)\\s*([A-Z]*)\\s*</CLOSINGBALANCE>",
                Pattern.CASE_INSENSITIVE).matcher(response);
        if (m.find()) {
            String qty = m.group(1).replace(",", "").trim();
            String unit = m.group(2).trim();
            return unit.isEmpty() ? qty : qty + " " + unit;
        }
        m = Pattern.compile(
                "<CLOSINGQTY[^>]*>\\s*([\\d.,\\-]+)\\s*([A-Z]*)\\s*</CLOSINGQTY>",
                Pattern.CASE_INSENSITIVE).matcher(response);
        if (m.find()) {
            String qty = m.group(1).replace(",", "").trim();
            String unit = m.group(2).trim();
            return unit.isEmpty() ? qty : qty + " " + unit;
        }
        return "0";
    }

    // ── Create invoice folder + blank PDFs ───────────────────────────────
    public String createFolders(String voucherNumber, String partyTally, String airSea, String mainFolder, boolean multiBox) {
        return createFolders(voucherNumber, partyTally, airSea, mainFolder, multiBox, false);
    }

    /** keepCase: use the party name as given (a folder-name override) instead of upper-casing it. */
    public String createFolders(String voucherNumber, String partyTally, String airSea, String mainFolder,
                                boolean multiBox, boolean keepCase) {
        String party = (keepCase ? partyTally : partyTally.toUpperCase()).replaceAll("[\\\\/:*?\"<>|]", "_");
        String mode  = (airSea != null ? airSea : "AIR").toUpperCase();
        String base  = voucherNumber + " " + party + " " + mode;
        String folderName = "INV " + base;

        Path folderPath = Paths.get(mainFolder, folderName);
        try {
            Files.createDirectories(folderPath);
            // Multi-box DLs get a real packing list later via the separate Packing
            // Details upload step — a blank placeholder here would just be wrong.
            String[] pdfs = multiBox
                ? new String[] {
                    "INV " + base + ".pdf",
                    "TAX INV " + base + ".pdf"
                }
                : new String[] {
                    "INV " + base + ".pdf",
                    "PACKAGING LIST INV " + base + ".pdf",
                    "TAX INV " + base + ".pdf"
                };
            for (String pdf : pdfs) {
                Path pdfPath = folderPath.resolve(pdf);
                if (!Files.exists(pdfPath)) Files.write(pdfPath, blankPdfBytes());
            }
            log.info("Created invoice folder: {}", folderPath);
            return "OK:" + folderPath.toAbsolutePath();
        } catch (IOException e) {
            log.error("Folder creation error: {}", e.getMessage());
            return "ERROR: " + e.getMessage();
        }
    }

    // ── XML builder (mirrors Python build_xml) ───────────────────────────
    private String buildXml(List<TallyPartDTO> parts, TallyCreateRequest req,
                             List<String> addrLines, String mailingName) {
        double ex = req.getExchangeRate() > 0 ? req.getExchangeRate() : 1.0;
        String rawCurr = req.getCurrency() != null ? req.getCurrency().strip() : "DOLLAR";
        String curr = resolveCurrency(rawCurr);
        // Word-based currency masters (Dollar/Pound) store their symbol text with a
        // trailing space baked in, unlike the compact Rupee/Euro glyphs — confirmed
        // byte-for-byte against a manually-created Dollar reference voucher
        // (Sales_26172.txt: "DOLLAR 5155.20", "/DOLLAR  = " with two spaces). Only use
        // this padded form where curr is concatenated directly against a number in the
        // compound RATE/AMOUNT strings; the standalone UDF:AATPLRATELINEAB field still
        // wants the bare word ("DOLLAR"), so `curr` itself stays unpadded.
        String currAmt = curr.equals(EURO_ENTITY) ? curr : curr + " ";

        String party = req.getPartyTally();
        String vn    = req.getVoucherNumber();
        String vd    = req.getVoucherDate() != null ? req.getVoucherDate().replace("-", "") : "";
        String mode  = req.getAirSea() != null ? req.getAirSea() : "AIR";

        double tf = parts.stream().mapToDouble(TallyPartDTO::getAmount).sum();
        tf = round2(tf);
        double ti = round2(tf * ex);

        // Sulzer / Valve HSN logic
        boolean isSulzer = party.toUpperCase().startsWith("SULZER");
        String hsnCode = isSulzer ? "84139120" : "84819090";
        String hsnDesc = isSulzer ? "PARTS OF PUMPS" : "PARTS OF VALVE";
        String drawback = isSulzer ? "UNDER DRAWBACK SR.NO.8413" : "UNDER DRAWBACK SR.NO.848199B";
        String hsnSel   = isSulzer ? "Yes" : "";

        // The buyer name rides in PROFINVBUYNAMESTO at index 8018. It was dropped when Tally moved to
        // 7.1, because its old slot 8004 had been taken over by an unrelated flag, and was never put
        // back - so the name reached Tally in BASICBUYERNAME, which the export print does not read,
        // and the field simply stayed blank. 8018 is confirmed against vouchers in the live company.
        String buyerName = nvl(req.getBuyerName());
        String buyerAddr = nvl(req.getBuyerAddress());
        String basicBuyerName = !buyerName.isEmpty() ? buyerName : party;

        String addrBlock = addrListXml("ADDRESS", addrLines);
        String dispAddrBlock = addrListXml("DISPATCHFROMADDRESS", List.of(
                "GAT NO. 345, VILLAGE KASURDI (KB),",
                "PUNE-SATARA ROAD, TAL. BHOR, PUNE-412205,",
                "MAHARASHTRA, INDIA"));
        String buyerAddrBlock = addrListXml("BASICBUYERADDRESS",
                !buyerAddr.isEmpty() ? List.of(buyerAddr) : addrLines);
        // Consignee (Ship To) mirrors the party's own address — mirrors Python's build_xml,
        // which is the proven-working reference for populating this field in Tally's Party Details screen
        String consigneeMname = mailingName;
        String consigneeAddrBlock = udfAddrListXml("PROFINVCONGADDSTO", "8017", addrLines);

        // Inventory entries
        StringBuilder invXml = new StringBuilder();
        int partIdx = 0;
        for (TallyPartDTO p : parts) {
            boolean isFirstPart = partIdx++ == 0;
            // Non-Sulzer: only first part carries HSN; subsequent parts get empty HSN fields
            String pHsnCode  = (isSulzer || isFirstPart) ? hsnCode  : "";
            String pHsnDesc  = (isSulzer || isFirstPart) ? hsnDesc  : "";
            String pDrawback = (isSulzer || isFirstPart) ? drawback : "";
            String pHsnSel   = (isSulzer || isFirstPart) ? hsnSel  : "";
            double f   = p.getAmount();
            double inr = round2(f * ex);
            int qty    = Math.max(1, p.getQty());
            double ratePc    = p.getRatePc() > 0 ? p.getRatePc() : round2(f / qty);
            double ratePcInr = round2(ratePc * ex);
            String poNo   = nvl(p.getPoNo());
            String poSrNo = nvl(p.getPoSrNo());
            invXml.append(String.format("""
                       <ALLINVENTORYENTRIES.LIST>
                        <STOCKITEMNAME>%s</STOCKITEMNAME>
                        <GSTOVRDNISREVCHARGEAPPL>&#4; Not Applicable</GSTOVRDNISREVCHARGEAPPL>
                        <GSTOVRDNTAXABILITY>Exempt</GSTOVRDNTAXABILITY>
                        <GSTSOURCETYPE>Ledger</GSTSOURCETYPE><GSTLEDGERSOURCE>%s</GSTLEDGERSOURCE>
                        <HSNSOURCETYPE>Stock Group</HSNSOURCETYPE>
                        <HSNSTOCKGROUPSOURCE>FINISHED GOODS</HSNSTOCKGROUPSOURCE>
                        <GSTOVRDNSTOREDNATURE>Exports - LUT/Bond</GSTOVRDNSTOREDNATURE>
                        <GSTOVRDNTYPEOFSUPPLY>Goods</GSTOVRDNTYPEOFSUPPLY>
                        <GSTHSNNAME>%s</GSTHSNNAME><GSTHSNDESCRIPTION>%s</GSTHSNDESCRIPTION>
                        <ISDEEMEDPOSITIVE>No</ISDEEMEDPOSITIVE>
                        <RATE>%s%.2f = %s %.2f/NOS</RATE>
                        <AMOUNT>%s%.2f @ %s %.2f/%s = %s %.2f</AMOUNT>
                        <ACTUALQTY>%d NOS</ACTUALQTY><BILLEDQTY>%d NOS</BILLEDQTY>
                        <BATCHALLOCATIONS.LIST>
                         <GODOWNNAME>Main Location</GODOWNNAME><BATCHNAME>Primary Batch</BATCHNAME>
                         <DESTINATIONGODOWNNAME>Main Location</DESTINATIONGODOWNNAME>
                         <AMOUNT>%s%.2f @ %s %.2f/%s = %s %.2f</AMOUNT>
                         <ACTUALQTY>%d NOS</ACTUALQTY><BILLEDQTY>%d NOS</BILLEDQTY>
                        </BATCHALLOCATIONS.LIST>
                        <ACCOUNTINGALLOCATIONS.LIST>
                         <LEDGERNAME>%s</LEDGERNAME>
                         <ISDEEMEDPOSITIVE>No</ISDEEMEDPOSITIVE><ISPARTYLEDGER>No</ISPARTYLEDGER>
                         <AMOUNT>%s%.2f @ %s %.2f/%s = %s %.2f</AMOUNT>
                        </ACCOUNTINGALLOCATIONS.LIST>
                        <RATEDETAILS.LIST><GSTRATEDUTYHEAD>CGST</GSTRATEDUTYHEAD><GSTRATEVALUATIONTYPE>Based on Value</GSTRATEVALUATIONTYPE></RATEDETAILS.LIST>
                        <RATEDETAILS.LIST><GSTRATEDUTYHEAD>SGST/UTGST</GSTRATEDUTYHEAD><GSTRATEVALUATIONTYPE>Based on Value</GSTRATEVALUATIONTYPE></RATEDETAILS.LIST>
                        <RATEDETAILS.LIST><GSTRATEDUTYHEAD>IGST</GSTRATEDUTYHEAD><GSTRATEVALUATIONTYPE>Based on Value</GSTRATEVALUATIONTYPE></RATEDETAILS.LIST>
                        <UDF:STOVCHSTKITEMHSNCODE.LIST DESC="`Sto VCHStkItemHsNCode`" ISLIST="YES" TYPE="String" INDEX="8250">
                         <UDF:STOVCHSTKITEMHSNCODE DESC="`Sto VCHStkItemHsNCode`">%s</UDF:STOVCHSTKITEMHSNCODE>
                        </UDF:STOVCHSTKITEMHSNCODE.LIST>
                        <UDF:AMEYAINVDESCSTO.LIST DESC="`AmeyaInvDescSto`" ISLIST="YES" TYPE="String" INDEX="8257">
                         <UDF:AMEYAINVDESCSTO DESC="`AmeyaInvDescSto`">%s</UDF:AMEYAINVDESCSTO>
                        </UDF:AMEYAINVDESCSTO.LIST>
                        <UDF:AMEYAINVDETAILSTO.LIST DESC="`AmeyaInvDetailSto`" ISLIST="YES" TYPE="String" INDEX="8258">
                         <UDF:AMEYAINVDETAILSTO DESC="`AmeyaInvDetailSto`">%s</UDF:AMEYAINVDETAILSTO>
                        </UDF:AMEYAINVDETAILSTO.LIST>
                        <UDF:AMEYAINVHSNSTO.LIST DESC="`AmeyaInvHSNSto`" ISLIST="YES" TYPE="String" INDEX="8259">
                         <UDF:AMEYAINVHSNSTO DESC="`AmeyaInvHSNSto`">%s</UDF:AMEYAINVHSNSTO>
                        </UDF:AMEYAINVHSNSTO.LIST>
                        <UDF:AMEYAITEMPONOSTO.LIST DESC="`AmeyaItemPONoSto`" ISLIST="YES" TYPE="String" INDEX="8260">
                         <UDF:AMEYAITEMPONOSTO DESC="`AmeyaItemPONoSto`">%s</UDF:AMEYAITEMPONOSTO>
                        </UDF:AMEYAITEMPONOSTO.LIST>
                        <UDF:AMEYAITEMPOSOSRNOSTO.LIST DESC="`AmeyaItemPOSrNoSto`" ISLIST="YES" TYPE="String" INDEX="8261">
                         <UDF:AMEYAITEMPOSOSRNOSTO DESC="`AmeyaItemPOSrNoSto`">%s</UDF:AMEYAITEMPOSOSRNOSTO>
                        </UDF:AMEYAITEMPOSOSRNOSTO.LIST>
                        <UDF:EIAMSALESDETWEEKNOSTO.LIST DESC="`EIAMSalesDetWeekNoSto`" ISLIST="YES" TYPE="String" INDEX="7666">
                         <UDF:EIAMSALESDETWEEKNOSTO DESC="`EIAMSalesDetWeekNoSto`">%s</UDF:EIAMSALESDETWEEKNOSTO>
                        </UDF:EIAMSALESDETWEEKNOSTO.LIST>
                        <UDF:AMEYAITEMRATEPCSTO.LIST DESC="`AmeyaItemRatePcSto`" ISLIST="YES" TYPE="Number" INDEX="8262">
                         <UDF:AMEYAITEMRATEPCSTO DESC="`AmeyaItemRatePcSto`">%.2f</UDF:AMEYAITEMRATEPCSTO>
                        </UDF:AMEYAITEMRATEPCSTO.LIST>
                       </ALLINVENTORYENTRIES.LIST>
                    """,
                    escXml(p.getPartNo()), salesLedger, pHsnCode, pHsnDesc,
                    currAmt, ratePc, RS, ratePcInr,
                    currAmt, f, RS, ex, currAmt, RS, inr, qty, qty,
                    currAmt, f, RS, ex, currAmt, RS, inr, qty, qty,
                    salesLedger,
                    currAmt, f, RS, ex, currAmt, RS, inr,
                    pHsnSel, pHsnDesc, pDrawback, pHsnCode,
                    poNo, poSrNo, poSrNo, ratePc));
        }

        String partyCountry = nvl(req.getPartyCountry());
        return String.format("""
                <?xml version="1.0" encoding="UTF-8"?>
                <ENVELOPE>
                 <HEADER><TALLYREQUEST>Import Data</TALLYREQUEST></HEADER>
                 <BODY><IMPORTDATA>
                  <REQUESTDESC>
                   <REPORTNAME>Vouchers</REPORTNAME>
                   <STATICVARIABLES><SVCURRENTCOMPANY>%s</SVCURRENTCOMPANY></STATICVARIABLES>
                  </REQUESTDESC>
                  <REQUESTDATA><TALLYMESSAGE xmlns:UDF="TallyUDF">
                   <VOUCHER VCHTYPE="SALES EXPORT" ACTION="Create" OBJVIEW="Invoice Voucher View">
                %s
                %s
                %s
                    <DATE>%s</DATE><REFERENCEDATE>%s</REFERENCEDATE>
                    <COUNTRYOFRESIDENCE>%s</COUNTRYOFRESIDENCE>
                    <PARTYNAME>%s</PARTYNAME>
                    <VOUCHERTYPENAME>SALES EXPORT</VOUCHERTYPENAME>
                    <PARTYLEDGERNAME>%s</PARTYLEDGERNAME>
                    <VOUCHERNUMBER>%s</VOUCHERNUMBER>
                    <BASICBUYERNAME>%s</BASICBUYERNAME>
                    <REFERENCE>%s</REFERENCE>
                    <PARTYMAILINGNAME>%s</PARTYMAILINGNAME>
                    <CONSIGNEEMAILINGNAME>%s</CONSIGNEEMAILINGNAME>
                    <DISPATCHFROMNAME>AMEYA PRECISION ENGINEERS LIMITED</DISPATCHFROMNAME>
                    <DISPATCHFROMSTATENAME>Maharashtra</DISPATCHFROMSTATENAME>
                    <DISPATCHFROMPINCODE>412205</DISPATCHFROMPINCODE>
                    <DISPATCHFROMPLACE>PUNE</DISPATCHFROMPLACE>
                    <BILLTOPLACE>%s</BILLTOPLACE>
                    <SHIPTOPLACE>MUMBAI</SHIPTOPLACE>
                    <CMPGSTIN>27AALCA1679D1ZM</CMPGSTIN>
                    <CMPGSTREGISTRATIONTYPE>Regular</CMPGSTREGISTRATIONTYPE>
                    <CMPGSTSTATE>Maharashtra</CMPGSTSTATE>
                    <GSTREGISTRATIONTYPE>&#4; Unknown</GSTREGISTRATIONTYPE>
                    <PARTYCOUNTRY>%s</PARTYCOUNTRY>
                    <CONSIGNEEPINCODE>400099</CONSIGNEEPINCODE>
                    <CONSIGNEESTATENAME>Maharashtra</CONSIGNEESTATENAME>
                    <CONSIGNEECOUNTRYNAME>India</CONSIGNEECOUNTRYNAME>
                    <BASICDUEDATEOFPYMT>60 Days</BASICDUEDATEOFPYMT>
                    <ISINVOICE>Yes</ISINVOICE><PERSISTEDVIEW>Invoice Voucher View</PERSISTEDVIEW>
                    <VCHENTRYMODE>Item Invoice</VCHENTRYMODE>
                    <ISELIGIBLEFORITC>Yes</ISELIGIBLEFORITC>
                    <DIFFACTUALQTY>No</DIFFACTUALQTY>
                    <ISDELETED>No</ISDELETED><ISCANCELLED>No</ISCANCELLED><ISONHOLD>No</ISONHOLD>
                %s
                    <LEDGERENTRIES.LIST>
                     <LEDGERNAME>%s</LEDGERNAME>
                     <ISPARTYLEDGER>Yes</ISPARTYLEDGER><ISDEEMEDPOSITIVE>Yes</ISDEEMEDPOSITIVE>
                     <AMOUNT>-%s%.2f @ %s %.2f/%s = -%s %.2f</AMOUNT>
                     <BILLALLOCATIONS.LIST>
                      <NAME>%s</NAME><BILLTYPE>New Ref</BILLTYPE>
                      <AMOUNT>-%s%.2f @ %s %.2f/%s = -%s %.2f</AMOUNT>
                     </BILLALLOCATIONS.LIST>
                    </LEDGERENTRIES.LIST>
                    <UDF:AATPLRATELINE.LIST DESC="`AATPLRate Line`" ISLIST="YES" TYPE="Number" INDEX="9000">
                     <UDF:AATPLRATELINE DESC="`AATPLRate Line`">%.2f</UDF:AATPLRATELINE>
                    </UDF:AATPLRATELINE.LIST>
                    <UDF:AATPLRATELINEAB.LIST DESC="`AATPLRate LineAB`" ISLIST="YES" TYPE="String" INDEX="9002">
                     <UDF:AATPLRATELINEAB DESC="`AATPLRate LineAB`">%s</UDF:AATPLRATELINEAB>
                    </UDF:AATPLRATELINEAB.LIST>
                    <UDF:PROFINVSELTERMS.LIST DESC="`PROFINVSelTerms`" ISLIST="YES" TYPE="String" INDEX="8010">
                     <UDF:PROFINVSELTERMS DESC="`PROFINVSelTerms`">%s</UDF:PROFINVSELTERMS>
                    </UDF:PROFINVSELTERMS.LIST>
                    <UDF:PROFINVCONGNAMESTO.LIST DESC="`PROFINVCONGNAMESTO`" ISLIST="YES" TYPE="String" INDEX="8016">
                     <UDF:PROFINVCONGNAMESTO DESC="`PROFINVCONGNAMESTO`">%s</UDF:PROFINVCONGNAMESTO>
                    </UDF:PROFINVCONGNAMESTO.LIST>
                %s
                    <UDF:PROFINVBUYNAMESTO.LIST DESC="`PROFINVBUYNAMESTO`" ISLIST="YES" TYPE="String" INDEX="8018">
                     <UDF:PROFINVBUYNAMESTO DESC="`PROFINVBUYNAMESTO`">%s</UDF:PROFINVBUYNAMESTO>
                    </UDF:PROFINVBUYNAMESTO.LIST>
                    <UDF:PROFINVBUYADDSTO.LIST DESC="`PROFINVBUYAddSTO`" ISLIST="YES" TYPE="String" INDEX="8019">
                     <UDF:PROFINVBUYADDSTO DESC="`PROFINVBUYAddSTO`">%s</UDF:PROFINVBUYADDSTO>
                    </UDF:PROFINVBUYADDSTO.LIST>
                    <UDF:PROPOSTSHIPPRECARRRIAGE.LIST DESC="`PROpostShipPrecarrriage`" ISLIST="YES" TYPE="String" INDEX="8020">
                     <UDF:PROPOSTSHIPPRECARRRIAGE DESC="`PROpostShipPrecarrriage`">BY ROAD</UDF:PROPOSTSHIPPRECARRRIAGE>
                    </UDF:PROPOSTSHIPPRECARRRIAGE.LIST>
                    <UDF:PROPOSTSHIPVESSELNAME.LIST DESC="`PROpostShipVesselName`" ISLIST="YES" TYPE="String" INDEX="8024">
                     <UDF:PROPOSTSHIPVESSELNAME DESC="`PROpostShipVesselName`">%s</UDF:PROPOSTSHIPVESSELNAME>
                    </UDF:PROPOSTSHIPVESSELNAME.LIST>
                    <UDF:PROPOSTSHIPPROVPORTLOADING.LIST DESC="`PROpostShipProvPortLoading`" ISLIST="YES" TYPE="String" INDEX="8025">
                     <UDF:PROPOSTSHIPPROVPORTLOADING DESC="`PROpostShipProvPortLoading`">%s</UDF:PROPOSTSHIPPROVPORTLOADING>
                    </UDF:PROPOSTSHIPPROVPORTLOADING.LIST>
                    <UDF:PROPOSTSHIPPORTOFDISC.LIST DESC="`PROpostShipPortofDisc`" ISLIST="YES" TYPE="String" INDEX="8028">
                     <UDF:PROPOSTSHIPPORTOFDISC DESC="`PROpostShipPortofDisc`">%s</UDF:PROPOSTSHIPPORTOFDISC>
                    </UDF:PROPOSTSHIPPORTOFDISC.LIST>
                    <UDF:PROPOSTSHIPPROVFINALDEST.LIST DESC="`PROpostShipProvFinalDest`" ISLIST="YES" TYPE="String" INDEX="8029">
                     <UDF:PROPOSTSHIPPROVFINALDEST DESC="`PROpostShipProvFinalDest`">%s</UDF:PROPOSTSHIPPROVFINALDEST>
                    </UDF:PROPOSTSHIPPROVFINALDEST.LIST>
                    <UDF:PROPOSTSHIPCOUNTRYNAME.LIST DESC="`PROpostShipCountryName`" ISLIST="YES" TYPE="String" INDEX="8032">
                     <UDF:PROPOSTSHIPCOUNTRYNAME DESC="`PROpostShipCountryName`">%s</UDF:PROPOSTSHIPCOUNTRYNAME>
                    </UDF:PROPOSTSHIPCOUNTRYNAME.LIST>
                    <UDF:STOBTCHDETNETWT.LIST DESC="`StoBtchDetNetWt`" ISLIST="YES" TYPE="String" INDEX="8121">
                     <UDF:STOBTCHDETNETWT DESC="`StoBtchDetNetWt`">%s</UDF:STOBTCHDETNETWT>
                    </UDF:STOBTCHDETNETWT.LIST>
                    <UDF:STOBTCHDETGROSSWT.LIST DESC="`StoBtchDetGrossWt`" ISLIST="YES" TYPE="String" INDEX="8122">
                     <UDF:STOBTCHDETGROSSWT DESC="`StoBtchDetGrossWt`">%s</UDF:STOBTCHDETGROSSWT>
                    </UDF:STOBTCHDETGROSSWT.LIST>
                    <UDF:STOBOXSIZE.LIST DESC="`StoBoxSize`" ISLIST="YES" TYPE="String" INDEX="8228">
                     <UDF:STOBOXSIZE DESC="`StoBoxSize`">%s</UDF:STOBOXSIZE>
                    </UDF:STOBOXSIZE.LIST>
                    <UDF:SPPLEXSALESBOXTYPESTO.LIST DESC="`SPPLExSalesBoxTypeSto`" ISLIST="YES" TYPE="String" INDEX="8232">
                     <UDF:SPPLEXSALESBOXTYPESTO DESC="`SPPLExSalesBoxTypeSto`">%s</UDF:SPPLEXSALESBOXTYPESTO>
                    </UDF:SPPLEXSALESBOXTYPESTO.LIST>
                    <UDF:STOAREONENUMBERSTO.LIST DESC="`StoAREOneNumberSto`" ISLIST="YES" TYPE="String" INDEX="8233">
                     <UDF:STOAREONENUMBERSTO DESC="`StoAREOneNumberSto`">%s</UDF:STOAREONENUMBERSTO>
                    </UDF:STOAREONENUMBERSTO.LIST>
                    <UDF:AATPLAMEYAAUTHSINGSTO.LIST DESC="`AATPlAmeyaAuthsingSto`" ISLIST="YES" TYPE="String" INDEX="8239">
                     <UDF:AATPLAMEYAAUTHSINGSTO DESC="`AATPlAmeyaAuthsingSto`">MR. SHIRISH PANDE</UDF:AATPLAMEYAAUTHSINGSTO>
                    </UDF:AATPLAMEYAAUTHSINGSTO.LIST>
                   </VOUCHER>
                  </TALLYMESSAGE></REQUESTDATA>
                 </IMPORTDATA></BODY>
                </ENVELOPE>""",
                companyName,
                addrBlock, dispAddrBlock, buyerAddrBlock,
                vd, vd, partyCountry, party, party, vn,
                escXml(basicBuyerName), vn, escXml(mailingName), escXml(consigneeMname),
                nvl(req.getCountryDest()), partyCountry,
                invXml,
                party, currAmt, tf, RS, ex, currAmt, RS, ti, vn, currAmt, tf, RS, ex, currAmt, RS, ti,
                ex, curr,
                escXml(nvl(req.getTerms())),
                escXml(consigneeMname), consigneeAddrBlock,
                escXml(buyerName),
                escXml(!buyerAddr.isEmpty() ? buyerAddr : String.join("; ", addrLines)),
                mode,
                nvl(req.getPortLoading()), nvl(req.getPortDischarge()),
                nvl(req.getFinalDest()), nvl(req.getCountryDest()),
                nvl(req.getNetWeight()), nvl(req.getGrossWeight()),
                nvl(req.getBoxSize()),
                nvl(req.getBoxType()).isEmpty() ? "01 WOODEN BOX" : nvl(req.getBoxType()),
                vn);
    }

    // ── Helpers ──────────────────────────────────────────────────────────
    private String resolveCurrency(String c) {
        // Tally's currency masters here are configured inconsistently: Dollar/Pound use
        // plain text ("DOLLAR"/"POUND"), but Euro's master uses the actual "€" symbol —
        // matching whatever's actually in each currency master is required for Tally's
        // amount-string parser to resolve the ledger, or it silently drops the tag.
        // Confirmed byte-for-byte against a manually-created DOLLAR reference voucher
        // (Sales_26172.txt): the master's symbol text itself carries a trailing space
        // ("DOLLAR 5155.20", "/DOLLAR  = "  <- two spaces, one from the symbol + one
        // from the template's own " = "), unlike Rupee/Euro whose symbols are compact
        // glyphs with no built-in trailing space.
        if (c.equals(ES) || c.equalsIgnoreCase("EUR") || c.equalsIgnoreCase("EURO")) return EURO_ENTITY;
        if (c.equalsIgnoreCase("POUND") || c.equalsIgnoreCase("GBP")) return "POUND";
        return "DOLLAR";
    }

    private String addrListXml(String tag, List<String> lines) {
        if (lines == null || lines.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("      <").append(tag).append(".LIST TYPE=\"String\">\n");
        for (String l : lines) sb.append("       <").append(tag).append(">").append(escXml(l)).append("</").append(tag).append(">\n");
        sb.append("      </").append(tag).append(".LIST>");
        return sb.toString();
    }

    // Custom UDF fields (unlike native ones) must carry DESC + INDEX or Tally
    // cannot bind the incoming value to the field defined in its TDL.
    private String udfAddrListXml(String field, String index, List<String> lines) {
        if (lines == null || lines.isEmpty()) return "";
        String tag = "UDF:" + field;
        String desc = "`" + field + "`";
        StringBuilder sb = new StringBuilder("      <").append(tag)
                .append(".LIST DESC=\"").append(desc).append("\" ISLIST=\"YES\" TYPE=\"String\" INDEX=\"").append(index).append("\">\n");
        for (String l : lines) {
            sb.append("       <").append(tag).append(" DESC=\"").append(desc).append("\">")
              .append(escXml(l)).append("</").append(tag).append(">\n");
        }
        sb.append("      </").append(tag).append(".LIST>");
        return sb.toString();
    }

    /**
     * Escapes text for the XML sent to Tally. Letters outside plain ASCII (á, é, ü…) go as numeric
     * references such as &#225;: Tally reads the request bytes in the Windows codepage whatever the
     * declared charset, so a raw UTF-8 "á" arrives as "Ã¡". A reference is plain ASCII and Tally's
     * XML parser turns it back into the right letter (the same trick as EURO_ENTITY).
     */
    private static String escXml(String s) {
        if (s == null) return "";
        String esc = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
        StringBuilder sb = new StringBuilder(esc.length());
        esc.codePoints().forEach(cp -> {
            if (cp < 128) sb.append((char) cp);
            else sb.append("&#").append(cp).append(';');
        });
        return sb.toString();
    }

    /**
     * Tally's reply text. Tally labels its replies "charset=utf-8" but, when it answers with the
     * header "Unicode: No", the bytes are really in the Windows codepage, so "á" arrives as the single
     * byte 0xE1. Read as UTF-8 that byte is invalid and became "\uFFFD", which then got saved in the
     * address cache and printed on invoices as "ï¿½".
     */
    static String tallyText(HttpResponse<byte[]> resp) {
        byte[] bytes = resp.body() == null ? new byte[0] : resp.body();
        boolean ansi = resp.headers().firstValue("Unicode").map(v -> v.trim().equalsIgnoreCase("no")).orElse(false);
        if (!ansi) {
            try {
                return StandardCharsets.UTF_8.newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(bytes)).toString();
            } catch (java.nio.charset.CharacterCodingException e) {
                // Not UTF-8 after all; fall through to the Windows codepage.
            }
        }
        return new String(bytes, java.nio.charset.Charset.forName("windows-1252"));
    }

    private static String nvl(String s) { return s == null ? "" : s.strip(); }

    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }

    private static byte[] blankPdfBytes() {
        return ("%PDF-1.4\n1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n" +
                "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n" +
                "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << >> >>\nendobj\n" +
                "xref\n0 4\n0000000000 65535 f \n0000000009 00000 n \n0000000058 00000 n \n" +
                "0000000115 00000 n \ntrailer\n<< /Size 4 /Root 1 0 R >>\nstartxref\n204\n%%EOF")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
