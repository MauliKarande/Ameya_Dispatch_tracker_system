package com.ameya.invoicetracker.repository;

import com.ameya.invoicetracker.entity.InvoicePdfData;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface InvoicePdfDataRepository extends JpaRepository<InvoicePdfData, Long> {

    /** Latest recorded invoice for a DL — what the detail page shows the tick for. */
    Optional<InvoicePdfData> findTopByWorkOrderIdOrderByIdDesc(Long workOrderId);

    /**
     * Latest row that actually holds a checklist outcome. Rows imported purely as comparison
     * history have no result, and must not hide a real check result from the DL.
     */
    Optional<InvoicePdfData> findTopByWorkOrderIdAndResultJsonIsNotNullOrderByIdDesc(Long workOrderId);

    List<InvoicePdfData> findByWorkOrderIdOrderByIdDesc(Long workOrderId);

    /** The row already recorded for this exact PDF, so a re-check updates it instead of piling up. */
    Optional<InvoicePdfData> findTopByWorkOrderIdAndFileStorageIdOrderByIdDesc(Long workOrderId,
                                                                              Long fileStorageId);

    /**
     * The same party's previous invoice on the same shipment mode, excluding this DL —
     * the reference the consignee/buyer/port checks compare against.
     */
    @Query("""
           SELECT d FROM InvoicePdfData d
            WHERE d.partyTallyName = :party
              AND d.shipmentMode   = :mode
              AND d.workOrderId   <> :woId
              AND d.documentType   = 'COMMERCIAL'
            ORDER BY d.id DESC
           """)
    List<InvoicePdfData> findPreviousForParty(@Param("party") String party,
                                             @Param("mode") String mode,
                                             @Param("woId") Long woId);
}
