package com.ameya.invoicetracker.repository;

import com.ameya.invoicetracker.entity.AppSetting;
import org.springframework.data.jpa.repository.JpaRepository;

public interface AppSettingRepository extends JpaRepository<AppSetting, String> {
}
