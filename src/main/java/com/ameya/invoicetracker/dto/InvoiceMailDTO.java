package com.ameya.invoicetracker.dto;

import lombok.*;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/** Shapes used by the accountant's Send Invoice Mail page. */
public class InvoiceMailDTO {

    /** One invoiced DL in the queue. */
    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Row {
        private Long workOrderId;
        private String woNumber;
        private String customerName;
        private String invoiceNumber;
        private LocalDate invoiceDate;
        private String invoiceType;
        private String shipmentMode;
        private String currency;
        private Double invoiceValue;

        private String invoiceFileName;
        private Long invoiceFileId;
        private boolean sendSplit;
        /** A split customer whose invoice has only one PO, so it goes out unsplit. */
        private boolean onePo;
        private boolean mailPerSplit;
        private int splitCount;

        private String to;
        private String cc;
        private boolean contactMissing;
        /** Set when Accounts mails this customer by hand. */
        private String manualSender;

        /** Problem that stops a default send (no PDF, splits missing, no address), or null. */
        private String blocker;

        /** Latest attempt: SENT, FAILED or null if never tried. */
        private String lastStatus;
        private boolean lastTestMode;
        private LocalDateTime lastSentAt;
        private String lastSentBy;
        /** Real (non-test) successful sends. */
        private int sentCount;
        /** Worst delivery state across those sends; see InvoiceMailService.delivery. */
        private String delivery;
        private String deliveryDetail;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Attachment {
        private Long fileId;
        private String name;
        /** INVOICE or SPLIT */
        private String kind;
        private String poNumber;
        private long sizeKb;
        private String downloadUrl;
    }

    /** One mail as it will go out. */
    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Mail {
        private String subject;
        private List<Long> fileIds;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Preview {
        private Long workOrderId;
        private String woNumber;
        private String customerName;
        private String invoiceNumber;

        private String to;
        private String cc;
        private String bodyHtml;

        private List<Attachment> available;
        private List<Mail> mails;

        private boolean sendSplit;
        private boolean mailPerSplit;
        private List<String> warnings;

        private boolean testMode;
        private String testTo;
        private String testCc;
        private String from;

        private List<Log> history;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor
    public static class SendRequest {
        private String to;
        private String cc;
        /** Edited body; null means render the template per mail. */
        private String bodyHtml;
        private List<Mail> mails;
        /** Must be true to mail a DL whose invoice already went out for real. */
        private boolean resend;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor
    public static class BulkRequest {
        private List<Long> workOrderIds;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Result {
        private Long workOrderId;
        private String woNumber;
        private boolean ok;
        private String message;
        private int mailsSent;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Contact {
        private Long id;
        private String customerName;
        private String to;
        private String cc;
        private boolean sendSplit;
        private boolean mailPerSplit;
        private String notes;
        /** Person who mails this customer by hand. Null in a save request means leave it as it is. */
        private String manualSender;
        /** Tally ledger the customer maps to, for reference. */
        private String tallyName;
        private LocalDateTime updatedAt;
        private String updatedBy;
        private boolean saved;
        /** Saved addresses that bounced recently, with the reason. */
        private List<String> bounced;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class ContactChange {
        private String oldTo;
        private String newTo;
        private String oldCc;
        private String newCc;
        private String otherChanges;
        private String changedBy;
        private LocalDateTime changedAt;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class RecipientStatus {
        private String address;
        private String status;
        private String detail;
        private String at;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Template {
        private String body;
        private String signature;
        private String defaultCc;
        /** Company holidays, one per line, on which the monthly mail is not sent. */
        private String holidays;
        /** When the current month's monthly mail goes (read-only). */
        private String monthlyNext;
        private boolean testMode;
        private String testTo;
        private String testCc;
        private String from;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Log {
        private Long id;
        private Long workOrderId;
        private String woNumber;
        private String invoiceNumber;
        private String customerName;
        private String subject;
        private String to;
        private String cc;
        private String intendedTo;
        private String intendedCc;
        private String attachments;
        private String status;
        private boolean testMode;
        private String error;
        private String sentBy;
        private LocalDateTime sentAt;
        private String delivery;
        private String deliveryDetail;
        private LocalDateTime deliveryUpdatedAt;
        private List<RecipientStatus> recipients;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor
    public static class ScheduleRequest {
        private LocalDateTime runAt;
        /** SELECTED or ALL_READY */
        private String mode;
        private List<Long> workOrderIds;
        private LocalDate from;
        private LocalDate to;
        private String note;
    }

    @Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
    public static class Schedule {
        private Long id;
        private LocalDateTime runAt;
        private String mode;
        private int invoiceCount;
        private List<String> invoices;
        private LocalDate from;
        private LocalDate to;
        private String status;
        private String note;
        private String createdBy;
        private LocalDateTime createdAt;
        private LocalDateTime startedAt;
        private LocalDateTime finishedAt;
        private String summary;
        private List<Result> results;
    }
}
