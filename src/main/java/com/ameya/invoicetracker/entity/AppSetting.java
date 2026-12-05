package com.ameya.invoicetracker.entity;

import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

/** Small key/value store for settings edited from the UI (invoice mail template, mailbox token). */
@Entity
@Table(name = "app_settings")
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class AppSetting {
    @Id
    @Column(name = "setting_key", length = 100)
    private String key;

    @Lob
    @Column(name = "setting_value", columnDefinition = "NVARCHAR(MAX)")
    private String value;

    @Column private LocalDateTime updatedAt;
    @Column(length = 100) private String updatedBy;
}
