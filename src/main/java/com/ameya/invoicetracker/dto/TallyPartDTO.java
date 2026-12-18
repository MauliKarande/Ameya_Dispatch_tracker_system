package com.ameya.invoicetracker.dto;

import lombok.*;

@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class TallyPartDTO {
    private int row;
    private String partNo;
    private int qty;
    private double amount;
    private String poNo;
    private String poSrNo;
    private double ratePc;

    // Filled on send from the matching line of the customer's Sales Order in Tally, so the invoice
    // goes in "against the order" exactly as Accounts' hand-made invoices do. Null when no order
    // line matched - the part is then sent the old way, under its customer part number.
    private String orderStockItem;   // the order line's stock item, e.g. "083 507058709 276 A"
    private String orderNo;          // ORDERNO on the order line (the PO number)
    private String orderDueDateJd;   // ORDERDUEDATE JD attribute, copied from the order line
    private String orderDueDate;     // ORDERDUEDATE text, e.g. "22-Oct-26"
    private String orderDate;        // yyyyMMdd for AMSOOADTSTOSALESBATCH
    private String orderDrawingNo;
    private String orderVoucherNo;   // the Sales Order's own voucher number, for the report
}
