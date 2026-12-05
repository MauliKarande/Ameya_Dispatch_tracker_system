package com.ameya.invoicetracker.service;

import com.ameya.invoicetracker.dto.RevisionDiffDTO;
import com.ameya.invoicetracker.dto.TallyPartDTO;
import com.ameya.invoicetracker.entity.FileStorage;
import com.ameya.invoicetracker.repository.FileStorageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Works out what changed between two Excel versions of a DL, so a revision says what was
 * actually edited rather than only why.
 *
 * Lines are matched on part number plus PO number and PO serial, because the same part can
 * legitimately appear more than once against different PO lines.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RevisionDiffService {

    private final FileStorageRepository fileStorageRepository;
    private final ExcelParserService excelParser;

    /** Diffs a DL's Excel version against the version before it. */
    public RevisionDiffDTO diffAgainstPrevious(Long workOrderId, String customerName, int toVersion) {
        int fromVersion = toVersion - 1;
        RevisionDiffDTO dto = RevisionDiffDTO.builder()
                .fromVersion(fromVersion).toVersion(toVersion).build();
        if (fromVersion < 1) {
            dto.setNote("This is the first version — nothing to compare against");
            return dto;
        }

        List<FileStorage> excels = fileStorageRepository
                .findByWorkOrderIdAndFileTypeOrderByVersionDesc(workOrderId, FileStorage.FileType.EXCEL);
        FileStorage newer = findVersion(excels, toVersion);
        FileStorage older = findVersion(excels, fromVersion);
        if (newer == null || older == null) {
            dto.setNote("One of the two versions is no longer on file");
            return dto;
        }

        List<TallyPartDTO> newParts, oldParts;
        try {
            newParts = excelParser.parseParts(newer.getFilePath(), customerName);
            oldParts = excelParser.parseParts(older.getFilePath(), customerName);
        } catch (Exception e) {
            log.warn("Could not compare v{} with v{} for WO {}: {}", fromVersion, toVersion, workOrderId, e.getMessage());
            dto.setNote("The Excel files could not be read for comparison");
            return dto;
        }
        if (newParts == null || oldParts == null) {
            dto.setNote("The Excel files could not be read for comparison");
            return dto;
        }

        Map<String, TallyPartDTO> oldByKey = index(oldParts);
        Map<String, TallyPartDTO> newByKey = index(newParts);

        for (Map.Entry<String, TallyPartDTO> e : newByKey.entrySet()) {
            TallyPartDTO before = oldByKey.get(e.getKey());
            if (before == null) {
                dto.getAdded().add(line(e.getValue(), null));
            } else {
                String changes = describeChanges(before, e.getValue());
                if (changes != null) dto.getChanged().add(line(e.getValue(), changes));
            }
        }
        for (Map.Entry<String, TallyPartDTO> e : oldByKey.entrySet()) {
            if (!newByKey.containsKey(e.getKey())) dto.getRemoved().add(line(e.getValue(), null));
        }

        dto.getAdded().sort(Comparator.comparing(l -> nvl(l.getPartNo())));
        dto.getRemoved().sort(Comparator.comparing(l -> nvl(l.getPartNo())));
        dto.getChanged().sort(Comparator.comparing(l -> nvl(l.getPartNo())));

        dto.setComparable(true);
        dto.setAddedCount(dto.getAdded().size());
        dto.setRemovedCount(dto.getRemoved().size());
        dto.setChangedCount(dto.getChanged().size());
        dto.setRemovalsOnly(dto.getAddedCount() == 0 && dto.getChangedCount() == 0 && dto.getRemovedCount() > 0);
        return dto;
    }

    private FileStorage findVersion(List<FileStorage> files, int version) {
        return files.stream()
                .filter(f -> !f.isDeleted() && f.getVersion() != null && f.getVersion() == version)
                .findFirst().orElse(null);
    }

    /** Part number plus PO reference — the same part can appear against several PO lines. */
    private Map<String, TallyPartDTO> index(List<TallyPartDTO> parts) {
        Map<String, TallyPartDTO> map = new LinkedHashMap<>();
        for (TallyPartDTO p : parts) {
            if (p == null || p.getPartNo() == null || p.getPartNo().isBlank()) continue;
            String key = norm(p.getPartNo()) + "|" + norm(p.getPoNo()) + "|" + norm(p.getPoSrNo());
            map.putIfAbsent(key, p);
        }
        return map;
    }

    /** Null when the line is unchanged; otherwise a readable summary of the differences. */
    private String describeChanges(TallyPartDTO before, TallyPartDTO after) {
        List<String> parts = new ArrayList<>();
        if (before.getQty() != after.getQty())
            parts.add("qty " + before.getQty() + " → " + after.getQty());
        if (Math.abs(before.getAmount() - after.getAmount()) > 0.009)
            parts.add(String.format("amount %.2f → %.2f", before.getAmount(), after.getAmount()));
        if (Math.abs(before.getRatePc() - after.getRatePc()) > 0.009)
            parts.add(String.format("rate %.2f → %.2f", before.getRatePc(), after.getRatePc()));
        return parts.isEmpty() ? null : String.join(", ", parts);
    }

    private RevisionDiffDTO.Line line(TallyPartDTO p, String changes) {
        return RevisionDiffDTO.Line.builder()
                .row(p.getRow()).partNo(p.getPartNo()).qty(p.getQty()).amount(p.getAmount())
                .poNo(p.getPoNo()).poSrNo(p.getPoSrNo()).ratePc(p.getRatePc())
                .changes(changes).build();
    }

    private static String norm(String s) { return s == null ? "" : s.trim().toUpperCase(); }
    private static String nvl(String s)  { return s == null ? "" : s; }
}
