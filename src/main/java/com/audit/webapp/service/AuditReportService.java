package com.audit.webapp.service;

import com.audit.webapp.config.AuditProperties;
import com.audit.webapp.entity.GeneratedReport;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.repository.GeneratedReportRepository;
import com.audit.webapp.repository.IngestionBatchRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;

@Service
@RequiredArgsConstructor
@Slf4j
public class AuditReportService {

    private final TspReportGenerationService reportGen;
    private final GeneratedReportRepository reportRepo;
    private final IngestionBatchRepository batchRepo;
    private final AuditProperties props;

    @Transactional
    public GeneratedReport generateAndAudit(Long batchId, LocalDateTime from, LocalDateTime to, String tspFilter, String triggeredBy) throws Exception {
        IngestionBatch batch = batchRepo.findById(batchId).orElseThrow();
        File tmpFile;
        String fileName;
        if (tspFilter != null && !tspFilter.isBlank() && !tspFilter.equalsIgnoreCase("ALL")) {
            tmpFile = reportGen.generateSingleTspReportToFile(batchId, tspFilter, from, to);
            fileName = reportGen.generateFilename(tspFilter, from, to);
        } else {
            tmpFile = reportGen.generateAllTspReportsToFile(batchId, from, to, null);
            fileName = "All_TSP_Discrepancies_" + from.toLocalDate() + "_-_" + to.toLocalDate() + ".zip";
        }

        String sha = sha256(tmpFile);
        long size = tmpFile.length();
        GeneratedReport gr = GeneratedReport.builder()
                .batchId(batchId)
                .generatedAt(LocalDateTime.now())
                .generatedBy(triggeredBy)
                .dateFrom(from)
                .dateTo(to)
                .tspFilter(tspFilter)
                .fileName(fileName)
                .fileSizeBytes(size)
                .discrepancyCount(batch.getTotalDiscrepancyInstances())
                .checksumSha256(sha)
                .build();
        gr = reportRepo.save(gr);

        File dir = new File("./data/reports");
        dir.mkdirs();
        File out = new File(dir, gr.getId() + "_" + fileName);
        Files.copy(tmpFile.toPath(), out.toPath(), StandardCopyOption.REPLACE_EXISTING);
        Files.deleteIfExists(tmpFile.toPath());
        log.info("Audited report id={} batch={} file={} sha={} size={}", gr.getId(), batchId, fileName, sha, size);
        return gr;
    }

    public File getReportFile(Long reportId) {
        GeneratedReport gr = reportRepo.findById(reportId).orElseThrow();
        File f = new File("./data/reports", gr.getId() + "_" + gr.getFileName());
        if (!f.exists()) throw new RuntimeException("Report file not found on disk for id " + reportId);
        return f;
    }

    public byte[] getReportBytes(Long reportId) throws Exception {
        return Files.readAllBytes(getReportFile(reportId).toPath());
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream is = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) != -1) md.update(buf, 0, n);
        }
        return HexFormat.of().formatHex(md.digest());
    }
}
