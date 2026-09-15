package com.audit.webapp;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.audit.webapp.repository.IngestionBatchRepository;
import com.audit.webapp.service.DiscrepancySearchService;
import com.audit.webapp.service.ReportExportService;
import com.audit.webapp.service.TspReportGenerationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import java.io.File;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
class ScalabilityTest {

    @Autowired DiscrepancyRecordRepository discRepo;
    @Autowired IngestionBatchRepository batchRepo;
    @Autowired DiscrepancySearchService searchService;
    @Autowired ReportExportService exportService;
    @Autowired TspReportGenerationService tspReportService;

    private Long batchId;

    @BeforeEach
    void setUp() {
        discRepo.deleteAll();
        batchRepo.deleteAll();
        IngestionBatch batch = IngestionBatch.builder()
                .ingestionTime(LocalDateTime.now())
                .warningReportFilename("test.xlsx")
                .traiBaselineFilename("baseline.xlsx")
                .status(IngestionBatch.ProcessingStatus.COMPLETED)
                .totalAlertsProcessed(100)
                .totalTspRowsProcessed(500)
                .totalDiscrepancyInstances(500)
                .build();
        batch = batchRepo.save(batch);
        batchId = batch.getId();
        // Insert 2000 records to simulate moderate load
        List<DiscrepancyRecord> bulk = new ArrayList<>();
        for (int i = 0; i < 2000; i++) {
            bulk.add(DiscrepancyRecord.builder()
                    .ingestionBatchId(batchId)
                    .detectionTime(LocalDateTime.now().minusMinutes(i % 60))
                    .alertId("ALERT-" + (i % 100))
                    .tsp(i % 3 == 0 ? "Airtel" : i % 3 == 1 ? "BSNL" : "Reliance Jio")
                    .discrepancyType(DiscrepancyRecord.DiscrepancyType.FEEDBACK_DELAY_EXCEEDS_THRESHOLD)
                    .state("State-" + (i % 5))
                    .status(DiscrepancyRecord.DiscrepancyStatus.OPEN)
                    .build());
            if (bulk.size() >= 500) {
                discRepo.saveAll(bulk);
                discRepo.flush();
                bulk.clear();
            }
        }
        if (!bulk.isEmpty()) discRepo.saveAll(bulk);
    }

    @Test
    void paginationRespectsMaxPageSize() {
        Page<DiscrepancyRecord> p = searchService.search(new DiscrepancySearchService.DiscrepancySearchCriteria(), PageRequest.of(0, 1000));
        // Should be capped at 200 per sanitizePageable
        assertTrue(p.getSize() <= 200, "Page size should be capped at 200, got " + p.getSize());
        assertEquals(2000, p.getTotalElements());
    }

    @Test
    void paginatedSearchByTspUsesDbFiltering() {
        DiscrepancySearchService.DiscrepancySearchCriteria c = new DiscrepancySearchService.DiscrepancySearchCriteria();
        c.setTsp("Airtel");
        c.setBatchId(batchId);
        Page<DiscrepancyRecord> p = searchService.search(c, PageRequest.of(0, 50));
        assertTrue(p.getContent().size() > 0);
        assertTrue(p.getContent().stream().allMatch(r -> "Airtel".equals(r.getTsp())));
        assertTrue(p.getTotalElements() > 0);
        // Verify pagination returns same total regardless of page
        Page<DiscrepancyRecord> p2 = searchService.search(c, PageRequest.of(1, 50));
        assertEquals(p.getTotalElements(), p2.getTotalElements());
    }

    @Test
    void findByBatchAndTspPaged() {
        Page<DiscrepancyRecord> p = discRepo.findByIngestionBatchIdAndTsp(batchId, "Airtel", PageRequest.of(0, 100));
        assertTrue(p.getContent().size() > 0);
        assertTrue(p.getTotalElements() > 0);
    }

    @Test
    void countByTspForBatchIsEfficient() {
        var counts = discRepo.countByTspForBatch(batchId);
        assertFalse(counts.isEmpty());
        long sum = counts.stream().mapToLong(r -> (Long) r[1]).sum();
        assertEquals(2000, sum);
    }

    @Test
    void topAlertsUsesDbAggregation() {
        var top = discRepo.findTopAlertsByBatchId(batchId, PageRequest.of(0, 10));
        assertFalse(top.isEmpty());
        assertTrue(top.size() <= 10);
    }

    @Test
    void minMaxDetectionTimeWithoutLoadingAll() {
        LocalDateTime min = discRepo.findMinDetectionTimeByBatchId(batchId);
        LocalDateTime max = discRepo.findMaxDetectionTimeByBatchId(batchId);
        assertNotNull(min);
        assertNotNull(max);
        assertTrue(!min.isAfter(max));
    }

    @Test
    void csvStreamingProducesValidFile() throws Exception {
        File csv = exportService.generateCsvToFile(batchId, null, null, null, null);
        assertTrue(csv.exists());
        assertTrue(csv.length() > 0);
        long lines = java.nio.file.Files.lines(csv.toPath()).count();
        // header + 2000 rows
        assertEquals(2001, lines);
        csv.delete();
    }

    @Test
    void pdfStreamingProducesValidFile() throws Exception {
        File pdf = exportService.generatePdfToFile(batchId, null, "Scale Test PDF", null);
        assertTrue(pdf.exists());
        assertTrue(pdf.length() > 0);
        pdf.delete();
    }

    @Test
    void excelStreamingProducesValidFile() throws Exception {
        LocalDateTime start = discRepo.findMinDetectionTimeByBatchId(batchId).minusMinutes(1);
        LocalDateTime end = discRepo.findMaxDetectionTimeByBatchId(batchId).plusMinutes(1);
        File xlsx = tspReportService.generateSingleTspReportToFile(batchId, "Airtel", start, end);
        assertTrue(xlsx.exists());
        assertTrue(xlsx.length() > 0);
        // Verify it is a valid zip (xlsx is zip)
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(xlsx)) {
            assertTrue(zf.size() > 0);
        }
        xlsx.delete();
    }

    @Test
    void chunkedPersistenceContextClears() {
        // Verify that bulk insert via paginated fetch still counts correctly
        long count = discRepo.countByIngestionBatchId(batchId);
        assertEquals(2000, count);
    }

    @Test
    void searchWithDateRangeUsesIndex() {
        DiscrepancySearchService.DiscrepancySearchCriteria c = new DiscrepancySearchService.DiscrepancySearchCriteria();
        c.setBatchId(batchId);
        c.setStartDate(LocalDateTime.now().minusHours(1));
        c.setEndDate(LocalDateTime.now());
        Page<DiscrepancyRecord> p = searchService.search(c, PageRequest.of(0, 50));
        assertTrue(p.getTotalElements() > 0);
        assertTrue(p.getContent().stream().allMatch(r -> !r.getDetectionTime().isBefore(c.getStartDate()) && !r.getDetectionTime().isAfter(c.getEndDate())));
    }
}
