package com.audit.webapp.controller;

import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.entity.ReportJob;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.audit.webapp.repository.IngestionBatchRepository;
import com.audit.webapp.repository.ReportJobRepository;
import com.audit.webapp.service.ReportExportService;
import com.audit.webapp.service.ReportJobService;
import com.audit.webapp.service.TspReportGenerationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.*;

import java.io.File;
import java.time.LocalDateTime;
import java.util.Map;

@Controller
@RequestMapping("/reports")
@RequiredArgsConstructor
@Slf4j
public class TspReportController {

    private final TspReportGenerationService reportService;
    private final ReportExportService exportService;
    private final IngestionBatchRepository batchRepository;
    private final DiscrepancyRecordRepository discrepancyRepository;
    private final ReportJobService reportJobService;
    private final ReportJobRepository reportJobRepository;

    @GetMapping("/download-all-tsp")
    public ResponseEntity<FileSystemResource> downloadAllTspReports(
            @RequestParam(required = false) Long batchId,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate) {
        try {
            IngestionBatch batch = getBatch(batchId);
            if (batch == null) return ResponseEntity.badRequest().build();
            LocalDateTime start = startDate != null ? LocalDateTime.parse(startDate) : getMinDate(batch.getId());
            LocalDateTime end = endDate != null ? LocalDateTime.parse(endDate) : getMaxDate(batch.getId());
            log.info("Streaming all TSP reports for batch {}, range: {} to {}", batch.getId(), start, end);
            File zip = reportService.generateAllTspReportsToFile(batch.getId(), start, end, null);
            String zipFilename = "All_TSP_Discrepancies_" + start.format(java.time.format.DateTimeFormatter.ofPattern("d_MMMM_yy")) + "_-_" + end.format(java.time.format.DateTimeFormatter.ofPattern("d_MMMM_yy")) + ".zip";
            FileSystemResource res = new FileSystemResource(zip);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + zipFilename + "\"")
                    .contentType(MediaType.APPLICATION_OCTET_STREAM)
                    .contentLength(zip.length())
                    .body(res);
        } catch (Exception e) {
            log.error("Error generating TSP reports", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    @GetMapping("/download-tsp")
    public ResponseEntity<FileSystemResource> downloadSingleTspReport(
            @RequestParam String tsp,
            @RequestParam(required = false) Long batchId,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate) {
        try {
            IngestionBatch batch = getBatch(batchId);
            if (batch == null) return ResponseEntity.badRequest().build();
            LocalDateTime start = startDate != null ? LocalDateTime.parse(startDate) : getMinDate(batch.getId());
            LocalDateTime end = endDate != null ? LocalDateTime.parse(endDate) : getMaxDate(batch.getId());
            log.info("Streaming TSP report for {}, batch {}, range: {} to {}", tsp, batch.getId(), start, end);
            File file = reportService.generateSingleTspReportToFile(batch.getId(), tsp, start, end);
            String filename = reportService.generateFilename(tsp, start, end);
            FileSystemResource res = new FileSystemResource(file);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                    .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .contentLength(file.length())
                    .body(res);
        } catch (Exception e) {
            log.error("Error generating TSP report for " + tsp, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    // Async job creation for large reports — returns job ID polling
    @PostMapping("/async/generate")
    @ResponseBody
    public ResponseEntity<Map<String,Object>> createAsyncReport(
            @RequestParam(required = false) Long batchId,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(required = false) String tsp,
            @RequestParam(defaultValue = "EXCEL") String format,
            @RequestParam(required = false) String triggeredBy) {
        try {
            IngestionBatch batch = getBatch(batchId);
            if (batch == null) return ResponseEntity.badRequest().body(Map.of("error","batch not found"));
            LocalDateTime start = startDate != null ? LocalDateTime.parse(startDate) : getMinDate(batch.getId());
            LocalDateTime end = endDate != null ? LocalDateTime.parse(endDate) : getMaxDate(batch.getId());
            String tspFilter = (tsp != null && !tsp.isBlank()) ? tsp : "ALL";
            ReportJob job = reportJobService.createJob(batch.getId(), start, end, tspFilter, triggeredBy != null? triggeredBy:"web-ui", format);
            reportJobService.processJobAsync(job.getId());
            return ResponseEntity.ok(Map.of("jobId", job.getId(), "status", job.getStatus().name()));
        } catch (Exception e) {
            log.error("Async report create failed", e);
            return ResponseEntity.internalServerError().body(Map.of("error", e.getMessage()));
        }
    }

    @GetMapping("/async/status/{jobId}")
    @ResponseBody
    public ResponseEntity<Map<String,Object>> jobStatus(@PathVariable Long jobId) {
        var job = reportJobRepository.findById(jobId).orElse(null);
        if (job == null) return ResponseEntity.notFound().build();
        return ResponseEntity.ok(Map.of(
                "jobId", job.getId(),
                "status", job.getStatus().name(),
                "progress", job.getProgressPct() != null? job.getProgressPct():0,
                "fileName", job.getFileName()!=null? job.getFileName():"",
                "error", job.getErrorMessage()!=null? job.getErrorMessage():""
        ));
    }

    @GetMapping("/async/download/{jobId}")
    public ResponseEntity<FileSystemResource> downloadJob(@PathVariable Long jobId) {
        try {
            File f = reportJobService.getJobFile(jobId);
            var job = reportJobRepository.findById(jobId).orElseThrow();
            String ct = job.getFileName().endsWith(".zip") ? "application/zip" : job.getFileName().endsWith(".csv") ? "text/csv" : job.getFileName().endsWith(".pdf") ? "application/pdf" : "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + job.getFileName() + "\"")
                    .contentType(MediaType.parseMediaType(ct))
                    .contentLength(f.length())
                    .body(new FileSystemResource(f));
        } catch (Exception e) {
            log.error("Download job failed", e);
            return ResponseEntity.notFound().build();
        }
    }

    private IngestionBatch getBatch(Long batchId) {
        if (batchId != null) return batchRepository.findById(batchId).orElse(null);
        return batchRepository.findTopByStatusOrderByIngestionTimeDesc(IngestionBatch.ProcessingStatus.COMPLETED).orElse(null);
    }

    private LocalDateTime getMinDate(Long batchId) {
        LocalDateTime v = discrepancyRepository.findMinDetectionTimeByBatchId(batchId);
        return v != null ? v : LocalDateTime.now().minusDays(7);
    }

    private LocalDateTime getMaxDate(Long batchId) {
        LocalDateTime v = discrepancyRepository.findMaxDetectionTimeByBatchId(batchId);
        return v != null ? v : LocalDateTime.now();
    }

    @GetMapping("/download-csv")
    public ResponseEntity<FileSystemResource> downloadCsv(@RequestParam(required = false) Long batchId) {
        try {
            IngestionBatch batch = getBatch(batchId);
            if (batch == null) return ResponseEntity.badRequest().build();
            File csv = exportService.generateCsvToFile(batch.getId(), null, null, null, null);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"Discrepancies_batch" + batch.getId() + ".csv\"")
                    .contentType(MediaType.parseMediaType("text/csv"))
                    .contentLength(csv.length())
                    .body(new FileSystemResource(csv));
        } catch (Exception e) {
            log.error("CSV failed", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    @GetMapping("/download-pdf")
    public ResponseEntity<FileSystemResource> downloadPdf(@RequestParam(required = false) Long batchId) {
        try {
            IngestionBatch batch = getBatch(batchId);
            if (batch == null) return ResponseEntity.badRequest().build();
            File pdf = exportService.generatePdfToFile(batch.getId(), null, "TSP Discrepancy Report — Batch #" + batch.getId() + " — Live DB trai_audit", null);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"Discrepancies_batch" + batch.getId() + ".pdf\"")
                    .contentType(MediaType.parseMediaType("application/pdf"))
                    .contentLength(pdf.length())
                    .body(new FileSystemResource(pdf));
        } catch (Exception e) {
            log.error("PDF failed", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    @GetMapping("/download-tsp-csv")
    public ResponseEntity<FileSystemResource> downloadTspCsv(@RequestParam String tsp, @RequestParam(required = false) Long batchId) {
        try {
            IngestionBatch batch = getBatch(batchId);
            if (batch == null) return ResponseEntity.badRequest().build();
            File csv = exportService.generateCsvToFile(batch.getId(), tsp, null, null, null);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + tsp.replace(" ","_") + "_batch" + batch.getId() + ".csv\"")
                    .contentType(MediaType.parseMediaType("text/csv"))
                    .contentLength(csv.length())
                    .body(new FileSystemResource(csv));
        } catch (Exception e) {
            log.error("CSV TSP failed", e);
            return ResponseEntity.internalServerError().build();
        }
    }

    @GetMapping("/download-tsp-pdf")
    public ResponseEntity<FileSystemResource> downloadTspPdf(@RequestParam String tsp, @RequestParam(required = false) Long batchId) {
        try {
            IngestionBatch batch = getBatch(batchId);
            if (batch == null) return ResponseEntity.badRequest().build();
            File pdf = exportService.generatePdfToFile(batch.getId(), tsp, "TSP Discrepancy Report — " + tsp + " — Batch #" + batch.getId(), null);
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + tsp.replace(" ","_") + "_batch" + batch.getId() + ".pdf\"")
                    .contentType(MediaType.parseMediaType("application/pdf"))
                    .contentLength(pdf.length())
                    .body(new FileSystemResource(pdf));
        } catch (Exception e) {
            log.error("PDF TSP failed", e);
            return ResponseEntity.internalServerError().build();
        }
    }
}
