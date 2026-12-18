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

        // An invoice with lines linked to Sales Orders goes as UTF-16 (with BOM), the way Tally
        // exports vouchers itself. Sent as UTF-8, Tally reads the Rupee sign in the amount strings
        // through its Windows codepage; plain lines survive that, but order-linked lines come in
        // with every amount at 0.00 (proven on 18-12-2026: the same XML as "test po 4" in UTF-8
        // zeroed, as "test po 5" in UTF-16 kept every amount). Unlinked invoices keep the
        // long-proven UTF-8 path untouched.
        boolean anyLinked = parts.stream().anyMatch(p -> !nvl(p.getOrderNo()).isEmpty());
        String contentType = "application/xml; charset=UTF-8";
        byte[] payload = xml.getBytes(StandardCharsets.UTF_8);
        if (anyLinked) {
            String x16 = xml.replaceFirst("^\\s*<\\?xml[^>]*\\?>\\s*", "").replace("\r\n", "\n").replace("\n", "\r\n");
            byte[] le = x16.getBytes(StandardCharsets.UTF_16LE);
            payload = new byte[le.length + 2];
            payload[0] = (byte) 0xFF; payload[1] = (byte) 0xFE;
            System.arraycopy(le, 0, payload, 2, le.length);
            contentType = "text/xml; charset=UTF-16";
        }
        log.info("Sending as {} ({} of {} lines linked to Sales Orders)",
                anyLinked ? "UTF-16" : "UTF-8", parts.stream().filter(p -> !nvl(p.getOrderNo()).isEmpty()).count(), parts.size());

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(15)).build();
            HttpRequest httpReq = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .header("Content-Type", contentType)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                    .timeout(Duration.ofSeconds(30)).build();
            String body = tallyText(client.send(httpReq, HttpResponse.BodyHandlers.ofByteArray()));
            log.info("Tally response: {}", body.length() > 200 ? body.substring(0, 200) : body);
            // Save last voucher number on success - real invoice numbers only, so a trial voucher
            // such as "test po 3" does not throw the next-number suggestion off.
            if ((body.contains("<CREATED>1</CREATED>") || body.contains("<ALTERED>1</ALTERED>"))
                    && nvl(req.getVoucherNumber()).matches("\\d+")) {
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

    // ── Link invoice lines to the customer's Sales Orders ─────────────────
    // Accounts make every export invoice "against the order": each line is picked from the open
    // Sales Order line for that PO. An imported line is only taken as picked when it carries what
    // Tally's own export of such a line carries - worked out on 18-12-2026 by re-importing Tally's
    // export of hand-made invoices ("test po", "test po 2"), which came in fully linked:
    //   * STOCKITEMNAME is the order line's stock item, never the customer part number
    //   * the batch carries ORDERNO, ORDERDUEDATE with the order line's own JD and P attributes,
    //     ADDLEXPENSEAMOUNT 0, and AMSOOADTSTOSALESBATCH = the order's OA date (header
    //     AMSOOADTSTO) or, for orders without one (Sulzer), the line's due date
    //   * AMEYASALESDUEDATE = stock item + due date + PO, plus the print-name/drawing/part UDFs
    // Without these Tally keeps the PO as text, does not select the order, and zeroes the amounts.

    /** One line of a Sales Order in Tally, with what is still left to invoice on it. */
    public static final class OrderLine {
        final String orderVoucherNo, orderNo, stockItem, custPartNo, srNo, drawingNo, dueJd, dueDate, orderDate;
        final double qty, rate;
        double remaining;
        OrderLine(String orderVoucherNo, String orderNo, String stockItem, String custPartNo, String srNo,
                  String drawingNo, String dueJd, String dueDate, String orderDate, double qty, double rate) {
            this.orderVoucherNo = orderVoucherNo; this.orderNo = orderNo; this.stockItem = stockItem;
            this.custPartNo = custPartNo; this.srNo = srNo; this.drawingNo = drawingNo; this.dueJd = dueJd;
            this.dueDate = dueDate; this.orderDate = orderDate; this.qty = qty; this.rate = rate;
            this.remaining = qty;
        }
        String key() { return orderKey(orderNo, stockItem, dueDate); }
    }

    private static String orderKey(String orderNo, String item, String due) {
        return nvl(orderNo).toUpperCase() + "|" + nvl(item).toUpperCase() + "|" + nvl(due).toUpperCase();
    }

    private static final Pattern VOUCHER_RX = Pattern.compile("<VOUCHER[ >].*?</VOUCHER>", Pattern.DOTALL);
    private static final Pattern INV_RX = Pattern.compile(
            "<ALLINVENTORYENTRIES\\.LIST>.*?</ALLINVENTORYENTRIES\\.LIST>", Pattern.DOTALL);
    private static final Pattern BATCH_RX = Pattern.compile(
            "<BATCHALLOCATIONS\\.LIST>.*?</BATCHALLOCATIONS\\.LIST>", Pattern.DOTALL);
    private static final Pattern DUE_RX = Pattern.compile("<ORDERDUEDATE\\s+JD=\"(\\d+)\"\\s+P=\"([^\"]*)\">");
    private static final Pattern NUM_RX = Pattern.compile("-?[0-9]+(?:\\.[0-9]+)?");

    /**
     * The voucher types that hold real customer orders. Tally's $$IsSalesOrder is also true for
     * ENQUIRY, QUOTATIONS and Proforma Invoice, which must never be invoiced against.
     */
    @Value("${app.tally.order-voucher-types:ORDER CONFERMATION,Opening Sales Order,Sales Order}")
    private String orderVoucherTypes;

    /**
     * Exports the vouchers under one Tally index ({@code collectionType} "Vouchers : VoucherType"
     * or "Vouchers : Ledger", {@code childOf} the type or ledger name) that pass {@code filter},
     * dated from {@code fromYmd} (yyyyMMdd; blank = two years back).
     * <p>
     * Tally answers one request at a time and the people using it wait meanwhile, so this must stay
     * cheap. Walking every voucher in the company (TYPE Voucher) took 30-70 s for Trillium and made
     * Tally look hung on 18-12-2026; going through an index takes about a second.
     */
    private String exportIndexedVouchers(String collectionType, String childOf, String filter, String fromYmd,
                                         String tallyServerOverride) throws Exception {
        java.time.LocalDate today = java.time.LocalDate.now();
        String from = nvl(fromYmd).matches("\\d{8}") ? fromYmd
                : today.minusYears(2).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        String to   = today.plusYears(1).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        String xml = String.format("""
                <ENVELOPE>
                 <HEADER><VERSION>1</VERSION><TALLYREQUEST>Export</TALLYREQUEST><TYPE>Collection</TYPE><ID>AmeyaPartyVch</ID></HEADER>
                 <BODY><DESC>
                  <STATICVARIABLES>
                   <SVCURRENTCOMPANY>%s</SVCURRENTCOMPANY>
                   <SVFROMDATE>%s</SVFROMDATE><SVTODATE>%s</SVTODATE>
                   <SVEXPORTFORMAT>$$SysName:XML</SVEXPORTFORMAT>
                  </STATICVARIABLES>
                  <TDL><TDLMESSAGE>
                   <COLLECTION NAME="AmeyaPartyVch" ISMODIFY="No">
                    <TYPE>%s</TYPE>
                    <CHILDOF>"%s"</CHILDOF>
                    <FETCH>VoucherNumber, Date, PartyLedgerName, VoucherTypeName, Reference, AllInventoryEntries.*, AllInventoryEntries.BatchAllocations.*</FETCH>
                    <FILTER>AmeyaPartyVchFilter</FILTER>
                   </COLLECTION>
                   %s
                  </TDLMESSAGE></TDL>
                 </DESC></BODY>
                </ENVELOPE>""", escXml(companyName), from, to, collectionType,
                escXml(childOf).replace("\"", ""), filter);
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
        HttpRequest httpReq = HttpRequest.newBuilder()
                .uri(URI.create(resolveTallyUrl(tallyServerOverride)))
                .header("Content-Type", "application/xml; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(xml, StandardCharsets.UTF_8))
                .timeout(Duration.ofSeconds(120)).build();
        return tallyText(client.send(httpReq, HttpResponse.BodyHandlers.ofByteArray()));
    }

    /**
     * Every Sales Order line Tally holds for the party, with the quantity already invoiced against it
     * (by the party's sales vouchers) taken off. Null when Tally cannot be read.
     */
    public List<OrderLine> fetchOpenOrderLines(String partyName, Collection<String> poNumbers,
                                               String tallyServerOverride) {
        // A Sales Order's Reference is its PO number (checked on all 223 Trillium orders), so only
        // the orders for this DL's POs are asked for. "Starting With" also catches "859106 REV 2".
        List<String> pos = poNumbers.stream().map(TallyInvoiceService::nvl).filter(s -> !s.isEmpty())
                .map(s -> s.replace("\"", "")).distinct().toList();
        if (pos.isEmpty()) return List.of();
        String party = escXml(partyName).replace("\"", "");
        String orderFilter = "<SYSTEM TYPE=\"Formulae\" NAME=\"AmeyaPartyVchFilter\">$PartyLedgerName = \"" + party
                + "\" AND " + pos.stream().map(p -> "$Reference Starting With \"" + escXml(p) + "\"")
                        .collect(java.util.stream.Collectors.joining(" OR ", "(", ")")) + "</SYSTEM>";
        try {
            StringBuilder orders = new StringBuilder();
            for (String type : orderVoucherTypes.split(",")) {
                if (type.isBlank()) continue;
                orders.append(exportIndexedVouchers("Vouchers : VoucherType", type.strip(), orderFilter, "", tallyServerOverride));
            }
            List<OrderLine> out = new ArrayList<>();
            String earliest = "";
            Matcher vm = VOUCHER_RX.matcher(orders);
            while (vm.find()) {
                String v = vm.group();
                String vchDate = tagText(v, "DATE");
                if (vchDate.matches("\\d{8}") && (earliest.isEmpty() || vchDate.compareTo(earliest) < 0)) earliest = vchDate;
                String vchNo = unescapeXml(tagText(v, "VOUCHERNUMBER"));
                String reference = unescapeXml(tagText(v, "REFERENCE"));
                String oaDate = tagText(INV_RX.matcher(v).replaceAll(""), "UDF:AMSOOADTSTO");
                Matcher im = INV_RX.matcher(v);
                while (im.find()) {
                    String l = im.group();
                    String item = unescapeXml(tagText(l, "STOCKITEMNAME"));
                    if (item.isEmpty()) continue;
                    String orderNo = unescapeXml(tagText(l, "ORDERNO"));
                    Matcher dm = DUE_RX.matcher(l);
                    String jd = "", due = "";
                    if (dm.find()) { jd = dm.group(1); due = dm.group(2).strip(); }
                    String od = oaDate.matches("\\d{8}") ? oaDate : dueToYmd(due);
                    out.add(new OrderLine(vchNo, orderNo.isEmpty() ? reference : orderNo, item,
                            unescapeXml(tagText(l, "UDF:EIAMSODETPARTNOSTO")),
                            tagText(l, "UDF:EIAMWEEKNODETSTO"),
                            unescapeXml(tagText(l, "UDF:EIAMSODETDRAWINGNOSTO")),
                            jd, due, od, firstNumber(tagText(l, "ACTUALQTY")), firstNumber(tagText(l, "RATE"))));
                }
            }
            if (out.isEmpty()) return out;
            // Take off what the party's invoices already cleared, batch by batch. Nothing can be
            // invoiced against an order before the order exists, so start at the oldest one.
            // Only invoices with a batch against one of these POs are sent back.
            String invoiceFilter = "<SYSTEM TYPE=\"Formulae\" NAME=\"AmeyaPartyVchFilter\">$$IsSales:$VoucherTypeName"
                    + " AND $$FilterCount:AllInventoryEntries:AmeyaInvHasPO > 0</SYSTEM>"
                    + "<SYSTEM TYPE=\"Formulae\" NAME=\"AmeyaInvHasPO\">$$FilterCount:BatchAllocations:AmeyaBatchIsPO > 0</SYSTEM>"
                    + "<SYSTEM TYPE=\"Formulae\" NAME=\"AmeyaBatchIsPO\">"
                    + pos.stream().map(p -> "$OrderNo Starting With \"" + escXml(p) + "\"")
                            .collect(java.util.stream.Collectors.joining(" OR ")) + "</SYSTEM>";
            String invoices = exportIndexedVouchers("Vouchers : Ledger", partyName, invoiceFilter, earliest, tallyServerOverride);
            Map<String, Double> invoiced = new HashMap<>();
            Matcher sv = VOUCHER_RX.matcher(invoices);
            while (sv.find()) {
                Matcher im = INV_RX.matcher(sv.group());
                while (im.find()) {
                    String l = im.group();
                    String item = unescapeXml(tagText(l, "STOCKITEMNAME"));
                    Matcher bm = BATCH_RX.matcher(l);
                    while (bm.find()) {
                        String b = bm.group();
                        String orderNo = unescapeXml(tagText(b, "ORDERNO"));
                        if (orderNo.isEmpty()) continue;
                        Matcher dm = DUE_RX.matcher(b);
                        String due = dm.find() ? dm.group(2).strip() : "";
                        invoiced.merge(orderKey(orderNo, item, due), firstNumber(tagText(b, "ACTUALQTY")), Double::sum);
                    }
                }
            }
            for (OrderLine o : out) {
                Double done = invoiced.get(o.key());
                if (done == null || done <= 0) continue;
                double take = Math.min(done, o.remaining);
                o.remaining -= take;
                invoiced.put(o.key(), done - take);
            }
            log.info("Read {} Sales Order lines from Tally for '{}' (POs {})", out.size(), partyName, pos);
            return out;
        } catch (Exception e) {
            log.warn("Sales Order fetch failed for '{}': {}", partyName, e.getMessage());
            return null;
        }
    }

    /**
     * Matches every part to an open line on the party's Sales Orders in Tally and fills the part's
     * order fields, so buildXml sends the invoice against the order. Match: same PO, then the
     * customer part number on the order line (or, where the order has none, the drawing number in
     * the order's stock item showing up in the part number), then the PO line number where the
     * order records one, then the earliest line that still has quantity left. Parts that match
     * nothing go in the old way. Returns one line of text per part saying what happened.
     */
    public List<String> linkSalesOrders(TallyCreateRequest req) {
        List<String> report = new ArrayList<>();
        if (req.getParts() == null || req.getParts().isEmpty()) return report;
        long t0 = System.currentTimeMillis();
        List<OrderLine> lines = fetchOpenOrderLines(req.getPartyTally(),
                req.getParts().stream().map(TallyPartDTO::getPoNo).toList(), req.getTallyServer());
        log.info("Sales Order lookup took {} ms", System.currentTimeMillis() - t0);
        if (lines == null) { report.add("NOT LINKED: could not read Sales Orders from Tally - invoice sent without order links."); return report; }
        if (lines.isEmpty()) { report.add("NOT LINKED: no Sales Orders in Tally for " + req.getPartyTally() + " - invoice sent without order links."); return report; }
        for (TallyPartDTO p : req.getParts()) {
            String po = nvl(p.getPoNo()), sr = nvl(p.getPoSrNo()), part = normPart(p.getPartNo());
            int qty = Math.max(1, p.getQty());
            String label = p.getPartNo() + " (PO " + (po.isEmpty() ? "-" : po) + (sr.isEmpty() ? "" : "/" + sr) + ")";
            List<OrderLine> samePo = lines.stream().filter(l -> samePo(l.orderNo, po)).toList();
            List<OrderLine> hits = samePo.stream().filter(l -> partMatches(l, part)).toList();
            // The order's part number may carry a revision the DL leaves off ("I1002507DC A" on the
            // order, "I1002507DC" on the DL) - accept either being the start of the other.
            if (hits.isEmpty()) hits = samePo.stream().filter(l -> partStartsLike(l, part)).toList();
            // Last resort: the PO line number on the order line matches the DL's.
            if (hits.isEmpty() && !sr.isEmpty())
                hits = samePo.stream().filter(l -> sr.equals(nvl(l.srNo))).toList();
            if (!sr.isEmpty()) {
                List<OrderLine> bySr = hits.stream().filter(l -> sr.equals(nvl(l.srNo))).toList();
                if (!bySr.isEmpty()) hits = bySr;
            }
            OrderLine pick = hits.stream().filter(l -> l.remaining >= qty - 0.0001).findFirst()
                    .orElse(hits.stream().filter(l -> l.remaining > 0.0001).findFirst().orElse(null));
            if (pick == null) {
                report.add("NOT LINKED: " + label + (samePo.isEmpty() ? " - no Sales Order for this PO in Tally"
                        : hits.isEmpty() ? " - no line on Sales Order " + samePo.get(0).orderVoucherNo + " matches this part"
                        : " - its order line is already fully invoiced"));
                continue;
            }
            pick.remaining -= qty;
            p.setOrderStockItem(pick.stockItem);
            p.setOrderNo(pick.orderNo);
            p.setOrderDueDateJd(pick.dueJd);
            p.setOrderDueDate(pick.dueDate);
            p.setOrderDate(pick.orderDate);
            p.setOrderDrawingNo(!nvl(pick.drawingNo).isEmpty() ? pick.drawingNo : drawingFromItem(pick.stockItem));
            p.setOrderVoucherNo(pick.orderVoucherNo);
            report.add("Linked: " + label + " -> " + pick.stockItem + ", Sales Order " + pick.orderVoucherNo
                    + ", due " + pick.dueDate
                    + (pick.remaining < -0.0001 ? String.format(" (more than the %.0f left on the order)", pick.remaining + qty) : "")
                    + (pick.rate > 0 && Math.abs(pick.rate - p.getRatePc()) >= 0.005
                        ? String.format(" (rate differs: order %.2f, DL %.2f)", pick.rate, p.getRatePc()) : ""));
        }
        return report;
    }

    private static boolean samePo(String orderNo, String po) {
        String o = nvl(orderNo).toUpperCase(), p = nvl(po).toUpperCase();
        return !p.isEmpty() && (o.equals(p) || o.startsWith(p + " "));
    }

    /** The order line names the customer part (ADAMS) or only carries our item name (Sulzer). */
    private static boolean partMatches(OrderLine l, String normPartNo) {
        if (normPartNo.isEmpty()) return false;
        String cust = normPart(l.custPartNo);
        if (!cust.isEmpty()) return cust.equals(normPartNo);
        String best = "";
        for (String chunk : drawingFromItem(l.stockItem).toUpperCase().split("[^A-Z0-9]+"))
            if (chunk.length() > best.length()) best = chunk;
        return best.length() >= 5 && normPartNo.contains(best);
    }

    private static boolean partStartsLike(OrderLine l, String normPartNo) {
        String cust = normPart(l.custPartNo);
        if (cust.length() < 5 || normPartNo.length() < 5) return false;
        return cust.startsWith(normPartNo) || normPartNo.startsWith(cust);
    }

    /** "083 2-204256659-02 060 R" -> "2-204256659-02": the item name minus its code and suffix tokens. */
    private static String drawingFromItem(String item) {
        String[] t = nvl(item).split("\\s+");
        return t.length >= 4 ? String.join(" ", Arrays.copyOfRange(t, 1, t.length - 2)) : nvl(item);
    }

    /** Part numbers on order lines sometimes carry a stray line break (stored as &#13;&#10;). */
    private static String normPart(String s) {
        return nvl(s).replaceAll("&#\\d+;", "").replaceAll("\\s+", "").toUpperCase();
    }

    /** "22-Oct-26" -> "20261022"; blank when it cannot be read. */
    private static String dueToYmd(String due) {
        try {
            return java.time.LocalDate.parse(nvl(due), java.time.format.DateTimeFormatter.ofPattern("d-MMM-yy", Locale.ENGLISH))
                    .format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
        } catch (Exception e) { return ""; }
    }

    private static double firstNumber(String s) {
        Matcher m = NUM_RX.matcher(nvl(s).replace(",", ""));
        return m.find() ? Double.parseDouble(m.group()) : 0;
    }

    private static String tagText(String block, String tag) {
        Matcher m = Pattern.compile("<" + Pattern.quote(tag) + "(?:\\s[^>]*)?>([^<]*)</" + Pattern.quote(tag) + ">")
                .matcher(block);
        return m.find() ? m.group(1).strip() : "";
    }

    /**
     * Last page of the invoice narration (AMEYAVCHNARRLASTPAGENOSTO). Tally works it out from the
     * printed length, which XML import cannot see, so this is an estimate from the line count -
     * the most common value Accounts ended up with on 313 export invoices of 2026-27. They correct
     * it on the voucher where the print runs longer or shorter.
     */
    static int estimateLastPage(int lines) {
        if (lines <= 1) return 1;
        if (lines <= 8) return 2;
        return 2 + (int) Math.ceil((lines - 8) / 6.0);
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
        return new InvoiceTotals(rawCurr, ex, tf, inrTotal(req.getParts(), ex));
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
        double ti = inrTotal(parts, ex);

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
            // Linked to a Sales Order line (see linkSalesOrders): the line goes in under the order's
            // stock item and carries the order fields Tally needs to take the order as picked.
            boolean linked = !nvl(p.getOrderNo()).isEmpty() && !nvl(p.getOrderStockItem()).isEmpty();
            String stockName = linked ? p.getOrderStockItem() : p.getPartNo();
            // Same tag order as Tally's own export: the order reference before the amount,
            // the due date and order date after the quantities.
            String batchOrderHead = "";
            String batchOrderXml = "";
            String lineOrderXml = "";
            if (linked) {
                String due = nvl(p.getOrderDueDate());
                String jd  = nvl(p.getOrderDueDateJd());
                batchOrderHead = String.format("""
                         <INDENTNO>&#4; Not Applicable</INDENTNO>
                         <ORDERNO>%s</ORDERNO>
                         <TRACKINGNUMBER>&#4; Not Applicable</TRACKINGNUMBER>
                    """, escXml(p.getOrderNo()));
                batchOrderXml = String.format("""
                         <ADDLEXPENSEAMOUNT>%s0.00 @ %s %.2f/%s = -%s 0.00</ADDLEXPENSEAMOUNT>
                         <ORDERDUEDATE%s P="%s">%s</ORDERDUEDATE>
                         <UDF:AMSOOADTSTOSALESBATCH.LIST DESC="`AmSOOADtStoSalesBatch`" ISLIST="YES" TYPE="Date" INDEX="6096">
                          <UDF:AMSOOADTSTOSALESBATCH DESC="`AmSOOADtStoSalesBatch`">%s</UDF:AMSOOADTSTOSALESBATCH>
                         </UDF:AMSOOADTSTOSALESBATCH.LIST>
                    """, currAmt, RS, ex, currAmt, RS,
                        jd.isEmpty() ? "" : " JD=\"" + jd + "\"", escXml(due), escXml(due),
                        escXml(nvl(p.getOrderDate())));
                lineOrderXml = String.format("""
                        <UDF:EIAMSALESDETDRAWINGNOSTO.LIST DESC="`EIAMSalesDetDrawingNoSto`" ISLIST="YES" TYPE="String" INDEX="7514">
                         <UDF:EIAMSALESDETDRAWINGNOSTO DESC="`EIAMSalesDetDrawingNoSto`">%s</UDF:EIAMSALESDETDRAWINGNOSTO>
                        </UDF:EIAMSALESDETDRAWINGNOSTO.LIST>
                        <UDF:EIAMSALESDETPARTNOSTO.LIST DESC="`EIAMSalesDetPartNoSto`" ISLIST="YES" TYPE="String" INDEX="7516">
                         <UDF:EIAMSALESDETPARTNOSTO DESC="`EIAMSalesDetPartNoSto`">%s</UDF:EIAMSALESDETPARTNOSTO>
                        </UDF:EIAMSALESDETPARTNOSTO.LIST>
                        <UDF:AMEYASALESDUEDATE.LIST DESC="`AmeyaSalesDueDate`" ISLIST="YES" TYPE="String" INDEX="7517">
                         <UDF:AMEYASALESDUEDATE DESC="`AmeyaSalesDueDate`">%s</UDF:AMEYASALESDUEDATE>
                        </UDF:AMEYASALESDUEDATE.LIST>
                        <UDF:STOVCHSTKITEMPRINTNAMEDET.LIST DESC="`Sto VCHStkItemPrintNameDet`" ISLIST="YES" TYPE="String" INDEX="8070">
                         <UDF:STOVCHSTKITEMPRINTNAMEDET DESC="`Sto VCHStkItemPrintNameDet`">%s</UDF:STOVCHSTKITEMPRINTNAMEDET>
                        </UDF:STOVCHSTKITEMPRINTNAMEDET.LIST>
                    """, escXml(nvl(p.getOrderDrawingNo())), escXml(nvl(p.getPartNo())),
                        escXml(stockName + due + p.getOrderNo()), escXml(stockName));
            }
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
                %s
                         <AMOUNT>%s%.2f @ %s %.2f/%s = %s %.2f</AMOUNT>
                         <ACTUALQTY>%d NOS</ACTUALQTY><BILLEDQTY>%d NOS</BILLEDQTY>
                %s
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
                %s
                       </ALLINVENTORYENTRIES.LIST>
                    """,
                    escXml(stockName), salesLedger, pHsnCode, pHsnDesc,
                    currAmt, ratePc, RS, ratePcInr,
                    currAmt, f, RS, ex, currAmt, RS, inr, qty, qty,
                    batchOrderHead,
                    currAmt, f, RS, ex, currAmt, RS, inr, qty, qty,
                    batchOrderXml,
                    salesLedger,
                    currAmt, f, RS, ex, currAmt, RS, inr,
                    pHsnSel, pHsnDesc, pDrawback, pHsnCode,
                    poNo, poSrNo, poSrNo, ratePc,
                    lineOrderXml));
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
                    <UDF:EXPORTENTRYDETAILSSTO.LIST DESC="`ExportEntryDetailsSto`" ISLIST="YES" TYPE="Logical" INDEX="8003">
                     <UDF:EXPORTENTRYDETAILSSTO DESC="`ExportEntryDetailsSto`">Yes</UDF:EXPORTENTRYDETAILSSTO>
                    </UDF:EXPORTENTRYDETAILSSTO.LIST>
                    <UDF:STOPROFORMAINVDET.LIST DESC="`STOProformaINVDet`" ISLIST="YES" TYPE="Logical" INDEX="8004">
                     <UDF:STOPROFORMAINVDET DESC="`STOProformaINVDet`">Yes</UDF:STOPROFORMAINVDET>
                    </UDF:STOPROFORMAINVDET.LIST>
                    <UDF:STOAREONEENTRY.LIST DESC="`StoAREOneEntry`" ISLIST="YES" TYPE="Logical" INDEX="8218">
                     <UDF:STOAREONEENTRY DESC="`StoAREOneEntry`">Yes</UDF:STOAREONEENTRY>
                    </UDF:STOAREONEENTRY.LIST>
                    <UDF:VCHEXPORTAREUTIREMARKSLOGSTO.LIST DESC="`VCHExportAREUTIRemarksLogSto`" ISLIST="YES" TYPE="Logical" INDEX="8237">
                     <UDF:VCHEXPORTAREUTIREMARKSLOGSTO DESC="`VCHExportAREUTIRemarksLogSto`">Yes</UDF:VCHEXPORTAREUTIREMARKSLOGSTO>
                    </UDF:VCHEXPORTAREUTIREMARKSLOGSTO.LIST>
                    <UDF:AMEYAVCHNARRLASTPAGENOSTO.LIST DESC="`AmeyaVchNarrLastPageNoSto`" ISLIST="YES" TYPE="Number" INDEX="8241">
                     <UDF:AMEYAVCHNARRLASTPAGENOSTO DESC="`AmeyaVchNarrLastPageNoSto`">%d</UDF:AMEYAVCHNARRLASTPAGENOSTO>
                    </UDF:AMEYAVCHNARRLASTPAGENOSTO.LIST>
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
                vn,
                estimateLastPage(parts.size()));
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
        // A request sent as UTF-16 is answered in UTF-16 little-endian, without a byte-order mark:
        // "<" then a zero byte. Read that as UTF-16, or "<CREATED>1</CREATED>" is never found.
        if (bytes.length >= 2 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xFE)
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        if (bytes.length >= 2 && bytes[0] != 0 && bytes[1] == 0)
            return new String(bytes, StandardCharsets.UTF_16LE);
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

    /**
     * The invoice's Rupee total: the sum of each line's rounded Rupee amount, exactly as the lines
     * are sent. Rounding the foreign total once instead (round2(tf * ex)) can be a paisa off the
     * lines, and Tally then rejects an order-linked voucher outright as unbalanced - DL-2026-0312
     * (Trillium, 15 lines) was 0.01 out on 18-12-2026 and failed with "Exceptions: 1".
     */
    private static double inrTotal(List<TallyPartDTO> parts, double ex) {
        long paise = 0;
        for (TallyPartDTO p : parts) paise += Math.round(round2(p.getAmount() * ex) * 100.0);
        return paise / 100.0;
    }

    private static byte[] blankPdfBytes() {
        return ("%PDF-1.4\n1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n" +
                "2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n" +
                "3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << >> >>\nendobj\n" +
                "xref\n0 4\n0000000000 65535 f \n0000000009 00000 n \n0000000058 00000 n \n" +
                "0000000115 00000 n \ntrailer\n<< /Size 4 /Root 1 0 R >>\nstartxref\n204\n%%EOF")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }
}
