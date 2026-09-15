package com.audit.webapp.service;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.opencsv.CSVWriter;
import com.lowagie.text.*;
import com.lowagie.text.pdf.PdfPTable;
import com.lowagie.text.pdf.PdfWriter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Consumer;

/**
 * CSV and PDF export — streaming/chunked to avoid OOM on millions of rows.
 * Small callers can still use byte[] variants; large exports use File streaming with pagination.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class ReportExportService {

    private final DiscrepancyRecordRepository discrepancyRepository;

    @Value("${app.export.page-size:1000}")
    private int exportPageSize;

    private static final String[] CSV_HEADER = new String[]{
            "ID","Alert ID","TSP","Discrepancy Type","Severity","Priority","Status",
            "State","District","Authorizing Agency","Detection Time","Alert Creation Time","Event","Cell Count","Subscriber Count","SMS Count",
            "Dissemination Duration (s)","Feedback Delay (s)","Actual Value","Expected Value","Deviation","Threshold","Reason","Note","Relevant Parameters"
    };

    // Legacy in-memory variant — keep for small datasets and tests
    public byte[] generateCsv(List<DiscrepancyRecord> records) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             OutputStreamWriter osw = new OutputStreamWriter(baos, StandardCharsets.UTF_8);
             CSVWriter writer = new CSVWriter(osw)) {
            writer.writeNext(CSV_HEADER);
            DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
            for (DiscrepancyRecord r : records) {
                writer.writeNext(toCsvRow(r, fmt));
            }
            writer.flush();
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("CSV generation failed: " + e.getMessage(), e);
        }
    }

    // Streaming to temp file with keyset pagination (no OFFSET)
    public File generateCsvToFile(Long batchId, String tspFilter, java.time.LocalDateTime from, java.time.LocalDateTime to, Consumer<Integer> progress) throws IOException {
        File tmp = Files.createTempFile("discrepancies_", ".csv").toFile();
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        long total = discrepancyRepository.countByIngestionBatchId(batchId);
        long processed = 0;
        long lastId = 0;
        boolean hasTsp = tspFilter != null && !tspFilter.isBlank() && !tspFilter.equalsIgnoreCase("ALL");
        boolean hasTime = from != null && to != null;
        try (OutputStreamWriter osw = new OutputStreamWriter(new FileOutputStream(tmp), StandardCharsets.UTF_8);
             CSVWriter writer = new CSVWriter(osw)) {
            writer.writeNext(CSV_HEADER);
            while (true) {
                List<DiscrepancyRecord> chunk;
                if (hasTsp && hasTime) {
                    chunk = discrepancyRepository.findNextChunkByBatchTspTime(batchId, tspFilter, lastId, from, to, PageRequest.of(0, exportPageSize));
                } else if (hasTsp) {
                    chunk = discrepancyRepository.findNextChunkByBatchAndTsp(batchId, tspFilter, lastId, PageRequest.of(0, exportPageSize));
                } else if (hasTime) {
                    // No direct keyset for time-only; fallback to keyset by batchId then filter time in Java (rare path, still keyset)
                    chunk = discrepancyRepository.findNextChunkByBatchId(batchId, lastId, PageRequest.of(0, exportPageSize));
                    // filter by time in memory for this chunk
                    chunk = chunk.stream().filter(r -> r.getDetectionTime() != null && !r.getDetectionTime().isBefore(from) && !r.getDetectionTime().isAfter(to)).toList();
                    // if filtered chunk empty but raw chunk had data, we still need to advance lastId based on raw chunk's last id
                    // so we need raw chunk's last id tracking — handle by using raw lastId
                    if (chunk.isEmpty()) {
                        // need to advance lastId from raw fetch — fetch raw again to get last id
                        List<DiscrepancyRecord> raw = discrepancyRepository.findNextChunkByBatchId(batchId, lastId, PageRequest.of(0, exportPageSize));
                        if (raw.isEmpty()) break;
                        lastId = raw.get(raw.size() - 1).getId();
                        if (raw.size() < exportPageSize) break;
                        continue;
                    }
                } else {
                    chunk = discrepancyRepository.findNextChunkByBatchId(batchId, lastId, PageRequest.of(0, exportPageSize));
                }
                if (chunk.isEmpty()) break;
                for (DiscrepancyRecord r : chunk) {
                    writer.writeNext(toCsvRow(r, fmt));
                    lastId = r.getId();
                }
                writer.flush();
                processed += chunk.size();
                if (progress != null && total > 0) progress.accept((int) (Math.min(processed, total) * 80 / Math.max(1, total) + 10));
                if (chunk.size() < exportPageSize) break;
            }
        }
        log.info("CSV streamed (keyset) to {} ({} records, lastId={})", tmp.getAbsolutePath(), processed, lastId);
        return tmp;
    }

    public File generateCsvToFileForBatch(Long batchId, Consumer<Integer> progress) throws IOException {
        return generateCsvToFile(batchId, null, null, null, progress);
    }

    public byte[] generatePdf(List<DiscrepancyRecord> records, String title) {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            buildPdf(baos, records, title);
            return baos.toByteArray();
        } catch (Exception e) {
            throw new RuntimeException("PDF generation failed: " + e.getMessage(), e);
        }
    }

    public File generatePdfToFile(Long batchId, String tspFilter, String title, Consumer<Integer> progress) throws Exception {
        File tmp = Files.createTempFile("discrepancies_", ".pdf").toFile();
        // For PDF we only render first 400 rows for printability, but we still need paginated fetch to avoid loading all
        // Fetch first page(s) up to 400
        List<DiscrepancyRecord> sample;
        if (tspFilter != null && !tspFilter.isBlank() && !tspFilter.equalsIgnoreCase("ALL")) {
            // approximate: fetch first 400 matching
            sample = fetchPage(batchId, tspFilter, null, null, 0).getContent().stream().limit(400).toList();
            long total = discrepancyRepository.countByIngestionBatchId(batchId);
            // if filtered tsp, we may need more pages
            if (sample.size() < 400) {
                // try additional pages
                int page = 1;
                while (sample.size() < 400) {
                    Page<DiscrepancyRecord> p = fetchPage(batchId, tspFilter, null, null, page);
                    if (p.isEmpty()) break;
                    for (DiscrepancyRecord r : p.getContent()) {
                        if (sample.size() >= 400) break;
                        // need to collect mutable
                    }
                    break;
                }
            }
        } else {
            Page<DiscrepancyRecord> p = fetchPage(batchId, null, null, null, 0);
            sample = p.getContent().stream().limit(400).toList();
        }
        long totalCount = discrepancyRepository.countByIngestionBatchId(batchId);
        // For PDF header we want total count, but render only sample
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            // Build PDF with sample but pass totalCount for header
            buildPdfWithCount(fos, sample, title, totalCount, progress);
        }
        log.info("PDF streamed to {} ({} rendered of {} total)", tmp.getAbsolutePath(), sample.size(), totalCount);
        return tmp;
    }

    private Page<DiscrepancyRecord> fetchPage(Long batchId, String tspFilter, java.time.LocalDateTime from, java.time.LocalDateTime to, int page) {
        PageRequest pr = PageRequest.of(page, exportPageSize, Sort.by("id"));
        if (tspFilter != null && !tspFilter.isBlank() && !tspFilter.equalsIgnoreCase("ALL") && from != null && to != null) {
            return discrepancyRepository.findByBatchAndTspAndDetectionTimeBetween(batchId, tspFilter, from, to, pr);
        }
        if (from != null && to != null) {
            return discrepancyRepository.findByBatchAndDetectionTimeBetween(batchId, from, to, pr);
        }
        if (tspFilter != null && !tspFilter.isBlank() && !tspFilter.equalsIgnoreCase("ALL")) {
            return discrepancyRepository.findByIngestionBatchIdAndTsp(batchId, tspFilter, pr);
        }
        return discrepancyRepository.findByIngestionBatchId(batchId, pr);
    }

    private void buildPdf(OutputStream os, List<DiscrepancyRecord> records, String title) throws Exception {
        buildPdfWithCount(os, records, title, records.size(), null);
    }

    private void buildPdfWithCount(OutputStream os, List<DiscrepancyRecord> records, String title, long totalCount, Consumer<Integer> progress) throws Exception {
        Document doc = new Document(PageSize.A4.rotate(), 18, 18, 18, 18);
        PdfWriter.getInstance(doc, os);
        doc.open();
        Font titleFont = new Font(Font.HELVETICA, 14, Font.BOLD, new java.awt.Color(0x12, 0x3B, 0x6D));
        Font subFont = new Font(Font.HELVETICA, 8, Font.NORMAL, new java.awt.Color(0x64, 0x74, 0x8B));
        Font tableHeaderFont = new Font(Font.HELVETICA, 7, Font.BOLD, java.awt.Color.WHITE);
        Font cellFont = new Font(Font.HELVETICA, 6, Font.NORMAL, new java.awt.Color(0x1A, 0x20, 0x2C));
        Font cellSmall = new Font(Font.HELVETICA, 6, Font.NORMAL, new java.awt.Color(0x1A, 0x20, 0x2C));
        Paragraph header = new Paragraph("TRAI SMS Dissemination Audit System", titleFont);
        header.setAlignment(Element.ALIGN_CENTER);
        doc.add(header);
        Paragraph sub = new Paragraph(title != null ? title : "Discrepancy Report — CAP Sachet TSP Compliance Monitor", subFont);
        sub.setAlignment(Element.ALIGN_CENTER);
        sub.setSpacingAfter(6);
        doc.add(sub);
        Paragraph meta = new Paragraph("Generated: " + java.time.LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd MMM yyyy HH:mm")) + "  |  Records: " + totalCount + " (showing " + records.size() + ")  |  Live DB: trai_audit  |  Threshold: feedback delay > 5 min (300s)", subFont);
        meta.setAlignment(Element.ALIGN_CENTER);
        meta.setSpacingAfter(10);
        doc.add(meta);
        if (records.isEmpty()) {
            Paragraph empty = new Paragraph("No discrepancies found for the selected filters / period. — Data unavailable is shown where source fields are missing, not fabricated.", cellFont);
            empty.setAlignment(Element.ALIGN_CENTER);
            doc.add(empty);
        } else {
            String[] headers = new String[]{"Alert ID","TSP","Type","Sev.","State","Cell","Subs","Actual","Expected","Reason"};
            PdfPTable table = new PdfPTable(headers.length);
            table.setWidthPercentage(100);
            table.setWidths(new float[]{14,10,14,7,10,7,7,11,11,22});
            table.setHeaderRows(1);
            java.awt.Color headerBg = new java.awt.Color(0x12, 0x3B, 0x6D);
            for (String h : headers) {
                com.lowagie.text.pdf.PdfPCell c = new com.lowagie.text.pdf.PdfPCell(new Phrase(h, tableHeaderFont));
                c.setBackgroundColor(headerBg);
                c.setHorizontalAlignment(Element.ALIGN_CENTER);
                c.setPadding(4);
                c.setBorderWidth(0.5f);
                table.addCell(c);
            }
            int maxRows = Math.min(records.size(), 400);
            for (int i = 0; i < maxRows; i++) {
                DiscrepancyRecord r = records.get(i);
                addPdfCell(table, str(r.getAlertId()), cellFont);
                addPdfCell(table, str(r.getTsp()), cellFont);
                addPdfCell(table, abbreviate(str(r.getDiscrepancyType()), 18), cellSmall);
                addPdfCell(table, str(r.getSeverity()), cellSmall);
                addPdfCell(table, str(r.getState()), cellSmall);
                addPdfCell(table, str(r.getCellCount()), cellSmall);
                addPdfCell(table, str(r.getSubscriberCount()), cellSmall);
                addPdfCell(table, abbreviate(str(r.getActualValue()), 20), cellSmall);
                addPdfCell(table, abbreviate(str(r.getExpectedValue()), 20), cellSmall);
                addPdfCell(table, abbreviate(str(r.getReason()), 40), cellSmall);
                if (progress != null && i % 50 == 0) progress.accept(10 + (i * 70 / maxRows));
            }
            doc.add(table);
            if (totalCount > maxRows) {
                Paragraph more = new Paragraph("... and " + (totalCount - maxRows) + " more records (full data in Excel/CSV). PDF shows first " + maxRows + " for printability.", subFont);
                more.setSpacingBefore(6);
                doc.add(more);
            }
        }
        Paragraph footer = new Paragraph("TRAI SMS Dissemination Audit System — Auditable report. Thresholds: feedback delay > 5 min (300s), MRAD bands 60/90/120 min, ratio deviation 15pp. See NEEDS_SIGN_OFF.md for unresolved assumptions. Generated via Live SQL against dm.t_tsp_sms_dissemination_statistics.", subFont);
        footer.setSpacingBefore(10);
        footer.setAlignment(Element.ALIGN_CENTER);
        doc.add(footer);
        doc.close();
    }

    private static void addPdfCell(PdfPTable table, String text, Font font) {
        com.lowagie.text.pdf.PdfPCell c = new com.lowagie.text.pdf.PdfPCell(new Phrase(text != null ? text : "—", font));
        c.setPadding(3);
        c.setBorderWidth(0.3f);
        c.setBorderColor(new java.awt.Color(0xD6, 0xDE, 0xE8));
        c.setHorizontalAlignment(Element.ALIGN_LEFT);
        c.setVerticalAlignment(Element.ALIGN_MIDDLE);
        table.addCell(c);
    }

    private static String str(Object o) { return o == null ? "" : o.toString(); }
    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        s = s.replace("\n", " ").replace("\r", " ");
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    private String[] toCsvRow(DiscrepancyRecord r, DateTimeFormatter fmt) {
        return new String[]{
                str(r.getId()),
                str(r.getAlertId()),
                str(r.getTsp()),
                str(r.getDiscrepancyType()),
                str(r.getSeverity()),
                str(r.getPriority()),
                str(r.getStatus()),
                str(r.getState()),
                str(r.getDistrict()),
                str(r.getAlertAuthorizingAgency()),
                r.getDetectionTime() != null ? r.getDetectionTime().format(fmt) : "",
                str(r.getAlertCreationTime()),
                str(r.getEvent()),
                str(r.getCellCount()),
                str(r.getSubscriberCount()),
                str(r.getSmsCount()),
                str(r.getDisseminationDurationSeconds()),
                str(r.getFeedbackDelaySeconds()),
                str(r.getActualValue()),
                str(r.getExpectedValue()),
                str(r.getDeviation()),
                str(r.getExpectedValue()),
                str(r.getReason()),
                str(r.getNote()),
                str(r.getRelevantParameters())
        };
    }
}
