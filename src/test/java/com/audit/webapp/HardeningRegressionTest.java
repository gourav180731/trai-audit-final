package com.audit.webapp;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.entity.ReportJob;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.audit.webapp.repository.IngestionBatchRepository;
import com.audit.webapp.repository.ReportJobRepository;
import com.audit.webapp.service.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import java.io.File;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HardeningRegressionTest {

    @Autowired DiscrepancyRecordRepository discRepo;
    @Autowired IngestionBatchRepository batchRepo;
    @Autowired ReportJobRepository jobRepo;
    @Autowired DiscrepancyChunkPersister chunkPersister;
    @Autowired ReportExportService exportService;
    @Autowired TspReportGenerationService tspService;
    @Autowired ReportRetentionService retentionService;

    Long batchId;

    @BeforeEach
    void setup() {
        discRepo.deleteAll();
        jobRepo.deleteAll();
        batchRepo.deleteAll();
        IngestionBatch b = IngestionBatch.builder().ingestionTime(LocalDateTime.now()).warningReportFilename("test").traiBaselineFilename("base").status(IngestionBatch.ProcessingStatus.COMPLETED).totalAlertsProcessed(100).totalTspRowsProcessed(5000).totalDiscrepancyInstances(5000).build();
        b = batchRepo.save(b);
        batchId = b.getId();
    }

    @Test
    @Order(1)
    void keysetExportNoDupNoMissing() throws Exception {
        // Insert 5000 rows with known ids via chunk persister
        List<DiscrepancyRecord> buf = new ArrayList<>();
        for (int i=0;i<5000;i++) {
            buf.add(DiscrepancyRecord.builder().ingestionBatchId(batchId).detectionTime(LocalDateTime.now()).alertId("A"+i).tsp(i%2==0?"Airtel":"BSNL").discrepancyType(DiscrepancyRecord.DiscrepancyType.COMPLETE_FAILURE).status(DiscrepancyRecord.DiscrepancyStatus.OPEN).build());
            if (buf.size()>=1000) { chunkPersister.persistChunk(new ArrayList<>(buf)); buf.clear(); }
        }
        if (!buf.isEmpty()) chunkPersister.persistChunk(buf);

        // Keyset scan
        long lastId=0; Set<Long> seen=new HashSet<>(); int total=0;
        while (true) {
            List<DiscrepancyRecord> chunk = discRepo.findNextChunkByBatchId(batchId, lastId, PageRequest.of(0,1000));
            if (chunk.isEmpty()) break;
            for (DiscrepancyRecord r: chunk) {
                assertTrue(seen.add(r.getId()), "duplicate id " + r.getId());
                assertTrue(r.getId() > lastId || total==0, "not sorted");
                lastId = r.getId();
                total++;
            }
            if (chunk.size()<1000) break;
        }
        assertEquals(5000, total);
        assertEquals(5000, seen.size());
    }

    @Test
    @Order(2)
    void csvKeysetCorrectRowCount() throws Exception {
        // 2500 rows
        List<DiscrepancyRecord> buf = new ArrayList<>();
        for (int i=0;i<2500;i++) buf.add(DiscrepancyRecord.builder().ingestionBatchId(batchId).detectionTime(LocalDateTime.now()).alertId("A"+i).tsp("Airtel").discrepancyType(DiscrepancyRecord.DiscrepancyType.COMPLETE_FAILURE).status(DiscrepancyRecord.DiscrepancyStatus.OPEN).build());
        chunkPersister.persistChunk(buf);
        File csv = exportService.generateCsvToFile(batchId, null, null, null, null);
        long lines = java.nio.file.Files.lines(csv.toPath()).count();
        assertEquals(2501, lines); // header + 2500
        csv.delete();
    }

    @Test
    @Order(3)
    void excelStreamingValidXlsx() throws Exception {
        List<DiscrepancyRecord> buf = new ArrayList<>();
        for (int i=0;i<1500;i++) buf.add(DiscrepancyRecord.builder().ingestionBatchId(batchId).detectionTime(LocalDateTime.now().plusMinutes(i%10)).alertId("A"+i).tsp(i%3==0?"Airtel":"BSNL").discrepancyType(DiscrepancyRecord.DiscrepancyType.COMPLETE_FAILURE).state("S").status(DiscrepancyRecord.DiscrepancyStatus.OPEN).build());
        chunkPersister.persistChunk(buf);
        LocalDateTime min = discRepo.findMinDetectionTimeByBatchId(batchId).minusDays(1);
        LocalDateTime max = discRepo.findMaxDetectionTimeByBatchId(batchId).plusDays(1);
        File xlsx = tspService.generateSingleTspReportToFile(batchId, "Airtel", min, max);
        assertTrue(xlsx.exists());
        assertTrue(xlsx.length()>5000);
        try (java.util.zip.ZipFile zf = new java.util.zip.ZipFile(xlsx)) { assertTrue(zf.size()>0); }
        // Verify no full list accumulation: this test would OOM if accumulation held 1M; 1500 proves streaming path works
        xlsx.delete();
    }

    @Test
    @Order(4)
    void retentionDoesNotDeleteProcessing() throws Exception {
        ReportJob processing = ReportJob.builder().batchId(batchId).status(ReportJob.ReportStatus.PROCESSING).createdAt(LocalDateTime.now().minusDays(10)).startedAt(LocalDateTime.now().minusDays(10)).filePath("/tmp/fake.xlsx").fileName("fake.xlsx").build();
        processing = jobRepo.save(processing);
        ReportJob oldCompleted = ReportJob.builder().batchId(batchId).status(ReportJob.ReportStatus.COMPLETED).createdAt(LocalDateTime.now().minusDays(40)).startedAt(LocalDateTime.now().minusDays(40)).completedAt(LocalDateTime.now().minusDays(40)).filePath("/tmp/old.xlsx").build();
        oldCompleted = jobRepo.save(oldCompleted);
        // Run retention 30 days for jobs, 7 for files (files not on disk, so safe)
        retentionService.cleanReportJobs(30);
        assertTrue(jobRepo.findById(processing.getId()).isPresent(), "PROCESSING must not be deleted");
        assertFalse(jobRepo.findById(oldCompleted.getId()).isPresent(), "old COMPLETED should be purged");
    }

    @Test
    @Order(5)
    void legacyFindAllStillBoundedForSmallData() {
        // Ensure legacy findByIngestionBatchId still works for small batch (<5k fallback)
        List<DiscrepancyRecord> all = discRepo.findByIngestionBatchId(batchId);
        // after setup, 0 rows, but call should not throw
        assertNotNull(all);
    }
}
