package com.audit.webapp.service;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.DiscrepancyRecord.DiscrepancyType;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFCellStyle;
import org.apache.poi.xssf.usermodel.XSSFColor;
import org.apache.poi.xssf.usermodel.XSSFFont;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;

import java.io.*;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Generates TSP-wise Excel reports matching sir's exact manual format.
 * Scalable: uses SXSSFWorkbook (streaming) + paginated DB reads to avoid OOM on millions of rows.
 * Small reports still use byte[] for backward compat; large reports use temp-file streaming.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TspReportGenerationService {

    private final DiscrepancyRecordRepository discrepancyRepository;

    @Value("${app.export.page-size:1000}")
    private int exportPageSize;

    private static final List<String> TSP_NAMES = Arrays.asList("Airtel", "BSNL", "Vodafone Idea", "Reliance Jio");
    
    private static final DateTimeFormatter TITLE_DATE_FORMATTER = DateTimeFormatter.ofPattern("dd MMMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter FILENAME_DATE_FORMATTER = DateTimeFormatter.ofPattern("d_MMMM_yy", Locale.ENGLISH);
    private static final DateTimeFormatter DATETIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS");

    /**
     * Legacy: Generate all 4 TSP reports for the given batch and date range (in-memory, for small datasets).
     */
    public Map<String, byte[]> generateAllTspReports(Long batchId, LocalDateTime startDate, LocalDateTime endDate) throws IOException {
        Map<String, byte[]> reports = new LinkedHashMap<>();
        for (String tsp : TSP_NAMES) {
            byte[] report = generateSingleTspReport(batchId, tsp, startDate, endDate);
            reports.put(tsp, report);
        }
        return reports;
    }

    /**
     * Legacy in-memory single TSP report (keeps exact format, uses XSSFWorkbook for small sizes).
     * For large datasets callers should use generateSingleTspReportToFile().
     */
    public byte[] generateSingleTspReport(Long batchId, String tsp, LocalDateTime startDate, LocalDateTime endDate) throws IOException {
        List<DiscrepancyRecord> allRecords = fetchAllForTsp(batchId, tsp, startDate, endDate);
        log.info("Generating report for TSP: {}, records found: {}", tsp, allRecords.size());
        XSSFWorkbook workbook = new XSSFWorkbook();
        buildWorkbook(workbook, tsp, startDate, endDate, allRecords);
        ByteArrayOutputStream os = new ByteArrayOutputStream();
        workbook.write(os);
        workbook.close();
        return os.toByteArray();
    }

    /**
     * Streaming single TSP report to temp file — uses SXSSFWorkbook and keyset chunk query.
     * No full-TSP List retained: each section streams 1000 rows at a time and writes directly.
     */
    public File generateSingleTspReportToFile(Long batchId, String tsp, LocalDateTime startDate, LocalDateTime endDate) throws IOException {
        log.info("Streaming report to file (incremental) for TSP: {}, batch={}, range {} to {}", tsp, batchId, startDate, endDate);
        SXSSFWorkbook workbook = new SXSSFWorkbook(100);
        workbook.setCompressTempFiles(true);
        try {
            buildWorkbookStreaming(workbook, batchId, tsp, startDate, endDate);
            File tmp = Files.createTempFile("tsp_" + tsp.replace(" ","_") + "_", ".xlsx").toFile();
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                workbook.write(fos);
            }
            log.info("Streaming report completed for TSP {} -> {}", tsp, tmp.getAbsolutePath());
            return tmp;
        } finally {
            workbook.dispose();
            workbook.close();
        }
    }

    /**
     * Incremental workbook builder: streams per section via keyset queries, no full list.
     */
    private void buildWorkbookStreaming(Workbook workbook, Long batchId, String tsp, LocalDateTime startDate, LocalDateTime endDate) {
        String sheetName = tsp.equals("Reliance Jio") ? "Jio" : tsp;
        Sheet sheet = workbook.createSheet(sheetName);

        CellStyle titleStyle = createTitleStyle(workbook);
        CellStyle sectionHeaderStyle = createSectionHeaderStyle(workbook);
        CellStyle columnHeaderStyle = createColumnHeaderStyle(workbook);
        CellStyle dataStyle = createDataStyle(workbook);
        CellStyle remarksStyle = createRemarksStyle(workbook);

        int currentRow = 0;
        Row titleRow = sheet.createRow(currentRow++);
        Cell titleCell = titleRow.createCell(0);
        String titleTspName = tsp.equals("Vodafone Idea") ? "VodafoneIdea" : tsp;
        String dateRange = startDate.format(TITLE_DATE_FORMATTER) + " - " + endDate.format(TITLE_DATE_FORMATTER);
        titleCell.setCellValue(titleTspName + " discrepancies from " + dateRange);
        titleCell.setCellStyle(titleStyle);
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 7));
        currentRow++;

        // Each section streams its types incrementally
        currentRow = addExpirySectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle);
        currentRow = addCompleteFailureSectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addZeroSubscriberSectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addStatisticsPendingSectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addDeltaPendingSectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addDisseminationDelaySectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addInordinateRatioSectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle);
        currentRow = addZeroPrefetchSectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addExpiredNonZeroSectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle);
        currentRow = addArithmeticMismatchSectionStreaming(sheet, batchId, tsp, startDate, endDate, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle);

        setColumnWidths(sheet);
    }

    /**
     * Streaming all TSP reports to a ZIP temp file.
     */
    public File generateAllTspReportsToFile(Long batchId, LocalDateTime startDate, LocalDateTime endDate, Consumer<Integer> progressCallback) throws IOException {
        File zipTmp = Files.createTempFile("all_tsp_", ".zip").toFile();
        try (FileOutputStream fos = new FileOutputStream(zipTmp);
             java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(fos)) {
            int idx = 0;
            for (String tsp : TSP_NAMES) {
                File xlsx = generateSingleTspReportToFile(batchId, tsp, startDate, endDate);
                String fn = generateFilename(tsp, startDate, endDate);
                zos.putNextEntry(new java.util.zip.ZipEntry(fn));
                Files.copy(xlsx.toPath(), zos);
                zos.closeEntry();
                Files.deleteIfExists(xlsx.toPath());
                idx++;
                if (progressCallback != null) progressCallback.accept(10 + (idx * 80 / TSP_NAMES.size()));
            }
        }
        return zipTmp;
    }

    private List<DiscrepancyRecord> fetchAllForTsp(Long batchId, String tsp, LocalDateTime start, LocalDateTime end) {
        // Use DB-side filtering with pagination to avoid loading full table then filtering in Java
        List<DiscrepancyRecord> result = new ArrayList<>();
        int page = 0;
        while (true) {
            Page<DiscrepancyRecord> p = discrepancyRepository.findByBatchAndTspAndDetectionTimeBetween(
                    batchId, tsp, start, end, PageRequest.of(page, exportPageSize, Sort.by("id")));
            result.addAll(p.getContent());
            if (!p.hasNext()) break;
            page++;
            if (page > 10000) { log.warn("Stopping fetch after 10000 pages for batch {} tsp {}", batchId, tsp); break; }
        }
        // Fallback: if DB date filter misses due to detectionTime not matching, also try without date filter and Java filter
        // But prefer DB path; only if result empty and batch has records, do lenient fetch
        if (result.isEmpty()) {
            long total = discrepancyRepository.countByIngestionBatchId(batchId);
            if (total > 0 && total < 5000) {
                // For small batches, fallback to legacy Java filtering to preserve existing behavior
                List<DiscrepancyRecord> all = discrepancyRepository.findByIngestionBatchId(batchId);
                return all.stream()
                        .filter(r -> r.getTsp().equalsIgnoreCase(tsp))
                        .filter(r -> !start.isAfter(r.getDetectionTime()) && !end.isBefore(r.getDetectionTime()))
                        .collect(Collectors.toList());
            }
        }
        return result;
    }

    private void buildWorkbook(Workbook workbook, String tsp, LocalDateTime startDate, LocalDateTime endDate, List<DiscrepancyRecord> allRecords) {
        String sheetName = tsp.equals("Reliance Jio") ? "Jio" : tsp;
        Sheet sheet = workbook.createSheet(sheetName);

        CellStyle titleStyle = createTitleStyle(workbook);
        CellStyle sectionHeaderStyle = createSectionHeaderStyle(workbook);
        CellStyle columnHeaderStyle = createColumnHeaderStyle(workbook);
        CellStyle dataStyle = createDataStyle(workbook);
        CellStyle remarksStyle = createRemarksStyle(workbook);

        int currentRow = 0;
        Row titleRow = sheet.createRow(currentRow++);
        Cell titleCell = titleRow.createCell(0);
        String titleTspName = tsp.equals("Vodafone Idea") ? "VodafoneIdea" : tsp;
        String dateRange = startDate.format(TITLE_DATE_FORMATTER) + " - " + endDate.format(TITLE_DATE_FORMATTER);
        titleCell.setCellValue(titleTspName + " discrepancies from " + dateRange);
        titleCell.setCellStyle(titleStyle);
        sheet.addMergedRegion(new CellRangeAddress(0, 0, 0, 7));
        currentRow++;

        currentRow = addExpirySection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle);
        currentRow = addCompleteFailureSection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addZeroSubscriberSection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addStatisticsPendingSection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addDeltaPendingSection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addDisseminationDelaySection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addInordinateRatioSection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle);
        currentRow = addZeroPrefetchSection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle, remarksStyle);
        currentRow = addExpiredNonZeroSection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle);
        currentRow = addArithmeticMismatchSection(sheet, allRecords, currentRow, sectionHeaderStyle, columnHeaderStyle, dataStyle);

        setColumnWidths(sheet);
    }

    private int addExpirySection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow, 
                                   CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                   CellStyle dataStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.DISSEMINATED_AFTER_EXPIRY)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Alert dissemination after Expiry Time instances");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 7));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "State", "Alert Push Time", "Start Time", "End Time", "Expiry Time", "Delay"};
        for (int i = 0; i < headers.length; i++) {
            Cell cell = colHeaders.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(columnHeaderStyle);
        }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getState(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
            createDataCell(dataRow, 4, extractFromRelevantParams(record, "startTime"), dataStyle);
            createDataCell(dataRow, 5, extractFromRelevantParams(record, "endTime"), dataStyle);
            createDataCell(dataRow, 6, extractFromRelevantParams(record, "expiryTime"), dataStyle);
            createDataCell(dataRow, 7, record.getDeviation(), dataStyle);
        }
        currentRow++;
        return currentRow;
    }

    private int addStatisticsPendingSection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                             CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                             CellStyle dataStyle, CellStyle remarksStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.STATISTICS_PENDING ||
                            r.getDiscrepancyType() == DiscrepancyType.STATISTICS_AWAITED)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        int firstDataRow = currentRow + 2;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Statistics Pending");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 4));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Remarks"};
        for (int i = 0; i < headers.length; i++) {
            Cell cell = colHeaders.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(columnHeaderStyle);
        }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getState(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
        }
        int lastDataRow = currentRow - 1;
        Row firstRow = sheet.getRow(firstDataRow);
        if (firstRow != null) {
            Cell remarksCell = firstRow.createCell(4);
            remarksCell.setCellValue("Statistics Pending");
            remarksCell.setCellStyle(remarksStyle);
            if (lastDataRow > firstDataRow) {
                try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 4, 4)); } catch (Exception ignored) {}
            }
        }
        currentRow++;
        return currentRow;
    }

    private int addDeltaPendingSection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                        CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                        CellStyle dataStyle, CellStyle remarksStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.DELTA_PENDING)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        int firstDataRow = currentRow + 2;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Delta Statistics Pending");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 6));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "State", "Alert Push Time", "Cell Count", "Subscriber Count", "Remarks"};
        for (int i = 0; i < headers.length; i++) {
            Cell cell = colHeaders.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(columnHeaderStyle);
        }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getState(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
            createDataCell(dataRow, 4, record.getCellCount(), dataStyle);
            createDataCell(dataRow, 5, record.getSubscriberCount(), dataStyle);
        }
        int lastDataRow = currentRow - 1;
        Row firstRow = sheet.getRow(firstDataRow);
        if (firstRow != null) {
            Cell remarksCell = firstRow.createCell(6);
            remarksCell.setCellValue("Delta Statistics Pending");
            remarksCell.setCellStyle(remarksStyle);
            if (lastDataRow > firstDataRow) {
                try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 6, 6)); } catch (Exception ignored) {}
            }
        }
        currentRow++;
        return currentRow;
    }

    private int addDisseminationDelaySection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                              CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                              CellStyle dataStyle, CellStyle remarksStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.PREFETCH_DURATION_MATRIX_BREACH ||
                            r.getDiscrepancyType() == DiscrepancyType.TOTAL_DURATION_MATRIX_BREACH)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        int firstDataRow = currentRow + 2;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Dissemination Delay");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 6));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Dissemination Duration", "Cell Count", "Remarks"};
        for (int i = 0; i < headers.length; i++) {
            Cell cell = colHeaders.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(columnHeaderStyle);
        }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getState(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
            createDataCell(dataRow, 4, formatDuration(record.getDisseminationDurationSeconds()), dataStyle);
            createDataCell(dataRow, 5, record.getCellCount(), dataStyle);
        }
        int lastDataRow = currentRow - 1;
        Row firstRow = sheet.getRow(firstDataRow);
        if (firstRow != null) {
            Cell remarksCell = firstRow.createCell(6);
            remarksCell.setCellValue("Dissemination Delay");
            remarksCell.setCellStyle(remarksStyle);
            if (lastDataRow > firstDataRow) {
                try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 6, 6)); } catch (Exception ignored) {}
            }
        }
        currentRow++;
        return currentRow;
    }

    private int addZeroSubscriberSection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                          CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                          CellStyle dataStyle, CellStyle remarksStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.ZERO_SUBSCRIBER_WITH_CELL_COUNT ||
                            r.getDiscrepancyType() == DiscrepancyType.ZERO_SUBSCRIBER_WITHOUT_CELL_COUNT)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        int firstDataRow = currentRow + 2;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Zero Subscriber Count");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 5));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Cell Count", "Remarks"};
        for (int i = 0; i < headers.length; i++) {
            Cell cell = colHeaders.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(columnHeaderStyle);
        }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getState(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
            createDataCell(dataRow, 4, record.getCellCount(), dataStyle);
        }
        int lastDataRow = currentRow - 1;
        Row firstRow = sheet.getRow(firstDataRow);
        if (firstRow != null) {
            Cell remarksCell = firstRow.createCell(5);
            remarksCell.setCellValue("Zero Subscriber Count");
            remarksCell.setCellStyle(remarksStyle);
            if (lastDataRow > firstDataRow) {
                try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 5, 5)); } catch (Exception ignored) {}
            }
        }
        currentRow++;
        return currentRow;
    }

    private int addCompleteFailureSection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                           CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                           CellStyle dataStyle, CellStyle remarksStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.COMPLETE_FAILURE)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        int firstDataRow = currentRow + 2;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Alert Dissemination Complete Failure");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 4));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Remarks"};
        for (int i = 0; i < headers.length; i++) {
            Cell cell = colHeaders.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(columnHeaderStyle);
        }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getState(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
        }
        int lastDataRow = currentRow - 1;
        Row firstRow = sheet.getRow(firstDataRow);
        if (firstRow != null) {
            Cell remarksCell = firstRow.createCell(4);
            remarksCell.setCellValue("Complete Failure");
            remarksCell.setCellStyle(remarksStyle);
            if (lastDataRow > firstDataRow) {
                try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 4, 4)); } catch (Exception ignored) {}
            }
        }
        currentRow++;
        return currentRow;
    }

    private int addInordinateRatioSection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                           CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                           CellStyle dataStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.INORDINATE_SUBSCRIBER_RATIO)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Inordinate Subscriber Count Ratio");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 7));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Report %", "TRAI %", "Deviation", "Remarks"};
        for (int i = 0; i < headers.length; i++) {
            Cell cell = colHeaders.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(columnHeaderStyle);
        }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getState(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
            createDataCell(dataRow, 4, record.getActualValue(), dataStyle);
            createDataCell(dataRow, 5, record.getExpectedValue(), dataStyle);
            createDataCell(dataRow, 6, record.getDeviation(), dataStyle);
            createDataCell(dataRow, 7, "Inordinate Ratio", dataStyle);
        }
        currentRow++;
        return currentRow;
    }

    private int addZeroPrefetchSection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                        CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                        CellStyle dataStyle, CellStyle remarksStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.DISSEMINATION_COMPLETED_ZERO_PREFETCH)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        int firstDataRow = currentRow + 2;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Dissemination Completed, Zero Pre-fetch");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 7));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Alert Total Subscriber Count", "Cell Count", "Subscriber Count", "Remarks"};
        for (int i = 0; i < headers.length; i++) {
            Cell cell = colHeaders.createCell(i);
            cell.setCellValue(headers[i]);
            cell.setCellStyle(columnHeaderStyle);
        }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getState(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
            createDataCell(dataRow, 4, extractFromRelevantParams(record, "alertTotalSubscribers"), dataStyle);
            createDataCell(dataRow, 5, record.getCellCount(), dataStyle);
            createDataCell(dataRow, 6, record.getSubscriberCount(), dataStyle);
        }
        int lastDataRow = currentRow - 1;
        Row firstRow = sheet.getRow(firstDataRow);
        if (firstRow != null) {
            Cell remarksCell = firstRow.createCell(7);
            remarksCell.setCellValue("Zero Pre-fetch");
            remarksCell.setCellStyle(remarksStyle);
            if (lastDataRow > firstDataRow) {
                try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 7, 7)); } catch (Exception ignored) {}
            }
        }
        currentRow++;
        return currentRow;
    }

    private CellStyle createTitleStyle(Workbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        font.setFontHeightInPoints((short) 14);
        style.setFont(font);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return style;
    }

    private CellStyle createSectionHeaderStyle(Workbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        font.setFontHeightInPoints((short) 14);
        style.setFont(font);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setFillForegroundColor(IndexedColors.YELLOW.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        return style;
    }

    private CellStyle createColumnHeaderStyle(Workbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setBold(true);
        font.setFontHeightInPoints((short) 14);
        style.setFont(font);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
        style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        return style;
    }

    private CellStyle createDataStyle(Workbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setFontHeightInPoints((short) 12);
        style.setFont(font);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        return style;
    }

    private CellStyle createRemarksStyle(Workbook workbook) {
        CellStyle style = workbook.createCellStyle();
        Font font = workbook.createFont();
        font.setFontHeightInPoints((short) 12);
        style.setFont(font);
        style.setAlignment(HorizontalAlignment.CENTER);
        style.setVerticalAlignment(VerticalAlignment.CENTER);
        style.setBorderTop(BorderStyle.THIN);
        style.setBorderBottom(BorderStyle.THIN);
        style.setBorderLeft(BorderStyle.THIN);
        style.setBorderRight(BorderStyle.THIN);
        return style;
    }

    private void createDataCell(Row row, int column, Object value, CellStyle style) {
        Cell cell = row.createCell(column);
        if (value == null) {
            cell.setCellValue("");
        } else if (value instanceof Integer) {
            cell.setCellValue((Integer) value);
        } else if (value instanceof Long) {
            cell.setCellValue((Long) value);
        } else {
            cell.setCellValue(value.toString());
        }
        cell.setCellStyle(style);
    }

    private String formatDuration(Long seconds) {
        if (seconds == null) return "";
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long secs = seconds % 60;
        return String.format("%02d:%02d:%02d", hours, minutes, secs);
    }

    private String formatDateTime(String dateTime) {
        if (dateTime == null || dateTime.isEmpty()) return "";
        try {
            LocalDateTime dt = LocalDateTime.parse(dateTime, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
            return dt.format(DATETIME_FORMATTER);
        } catch (Exception e) {
            return dateTime;
        }
    }

    private String extractFromRelevantParams(DiscrepancyRecord record, String key) {
        if (record.getRelevantParameters() == null) return "";
        String params = record.getRelevantParameters();
        String searchKey = key + "=";
        int startIdx = params.indexOf(searchKey);
        if (startIdx == -1) return "";
        startIdx += searchKey.length();
        int endIdx = params.indexOf(",", startIdx);
        if (endIdx == -1) endIdx = params.length();
        return params.substring(startIdx, endIdx).trim();
    }

    private void setColumnWidths(Sheet sheet) {
        int[] widths = {9, 24, 30, 26, 29, 30, 36, 24};
        for (int i = 0; i < widths.length; i++) {
            sheet.setColumnWidth(i, widths[i] * 256);
        }
    }

    private int addExpiredNonZeroSection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                          CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                          CellStyle dataStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.EXPIRED_NONZERO)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Expired Before Completion (total_expired / sms_count_expired > 0)");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 6));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "TSP", "Start Time", "End Time", "Expired Count", "capPlatform Remarks"};
        for (int i = 0; i < headers.length; i++) { Cell c = colHeaders.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle); }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getTsp(), dataStyle);
            createDataCell(dataRow, 3, formatDateTime(record.getAlertCreationTime()), dataStyle);
            createDataCell(dataRow, 4, formatDateTime(extractFromRelevantParams(record, "end_time")), dataStyle);
            createDataCell(dataRow, 5, record.getActualValue(), dataStyle);
            createDataCell(dataRow, 6, record.getNote(), dataStyle);
        }
        currentRow++;
        return currentRow;
    }

    private int addArithmeticMismatchSection(Sheet sheet, List<DiscrepancyRecord> allRecords, int startRow,
                                              CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle,
                                              CellStyle dataStyle) {
        List<DiscrepancyRecord> records = allRecords.stream()
                .filter(r -> r.getDiscrepancyType() == DiscrepancyType.ARITHMETIC_MISMATCH)
                .collect(Collectors.toList());
        if (records.isEmpty()) return startRow;
        int currentRow = startRow;
        Row sectionHeader = sheet.createRow(currentRow++);
        Cell headerCell = sectionHeader.createCell(0);
        headerCell.setCellValue("Data Integrity — Arithmetic Mismatch (success+failure+expired != total_subscribers)");
        headerCell.setCellStyle(sectionHeaderStyle);
        sheet.addMergedRegion(new CellRangeAddress(currentRow - 1, currentRow - 1, 0, 6));
        Row colHeaders = sheet.createRow(currentRow++);
        String[] headers = {"S. No.", "Identifier", "TSP", "Actual (success+failure+expired)", "Expected (total_subscribers)", "Deviation", "Reason"};
        for (int i = 0; i < headers.length; i++) { Cell c = colHeaders.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle); }
        int srNo = 1;
        for (DiscrepancyRecord record : records) {
            Row dataRow = sheet.createRow(currentRow++);
            createDataCell(dataRow, 0, srNo++, dataStyle);
            createDataCell(dataRow, 1, record.getAlertId(), dataStyle);
            createDataCell(dataRow, 2, record.getTsp(), dataStyle);
            createDataCell(dataRow, 3, record.getActualValue(), dataStyle);
            createDataCell(dataRow, 4, record.getExpectedValue(), dataStyle);
            createDataCell(dataRow, 5, record.getDeviation(), dataStyle);
            createDataCell(dataRow, 6, record.getReason(), dataStyle);
        }
        currentRow++;
        return currentRow;
    }

    // --- Streaming section helpers (keyset, no List accumulation) ---

    private int addExpirySectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                          int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int firstDataRow = -1; int currentRow = startRow;
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypeTime(batchId, tsp, lastId, DiscrepancyType.DISSEMINATED_AFTER_EXPIRY, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Alert dissemination after Expiry Time instances"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 7));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "State", "Alert Push Time", "Start Time", "End Time", "Expiry Time", "Delay"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} firstDataRow = currentRow; headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) {
                Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getState(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); createDataCell(dr,4,extractFromRelevantParams(r,"startTime"),dataStyle); createDataCell(dr,5,extractFromRelevantParams(r,"endTime"),dataStyle); createDataCell(dr,6,extractFromRelevantParams(r,"expiryTime"),dataStyle); createDataCell(dr,7,r.getDeviation(),dataStyle); lastId = r.getId();
            }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        return currentRow + 1;
    }

    private int addCompleteFailureSectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                   int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle, CellStyle remarksStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int firstDataRow = -1; int currentRow = startRow;
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypeTime(batchId, tsp, lastId, DiscrepancyType.COMPLETE_FAILURE, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Alert Dissemination Complete Failure"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 4));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Remarks"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} firstDataRow = currentRow; headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) {
                Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getState(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); lastId = r.getId();
            }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        int lastDataRow = currentRow -1; Row firstRow = sheet.getRow(firstDataRow); if (firstRow != null) { Cell rc = firstRow.createCell(4); rc.setCellValue("Complete Failure"); rc.setCellStyle(remarksStyle); if (lastDataRow > firstDataRow) try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 4, 4)); } catch (Exception ignored) {} }
        return currentRow + 1;
    }

    private int addZeroSubscriberSectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                  int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle, CellStyle remarksStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int firstDataRow = -1; int currentRow = startRow;
        List<DiscrepancyType> types = List.of(DiscrepancyType.ZERO_SUBSCRIBER_WITH_CELL_COUNT, DiscrepancyType.ZERO_SUBSCRIBER_WITHOUT_CELL_COUNT);
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypesTime(batchId, tsp, lastId, types, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Zero Subscriber Count"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 5));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Cell Count", "Remarks"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} firstDataRow = currentRow; headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) { Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getState(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); createDataCell(dr,4,r.getCellCount(),dataStyle); lastId = r.getId(); }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        int lastDataRow = currentRow -1; Row fr = sheet.getRow(firstDataRow); if (fr != null) { Cell rc = fr.createCell(5); rc.setCellValue("Zero Subscriber Count"); rc.setCellStyle(remarksStyle); if (lastDataRow > firstDataRow) try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 5, 5)); } catch (Exception ignored) {} }
        return currentRow + 1;
    }

    private int addStatisticsPendingSectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                     int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle, CellStyle remarksStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int firstDataRow = -1; int currentRow = startRow;
        List<DiscrepancyType> types = List.of(DiscrepancyType.STATISTICS_PENDING, DiscrepancyType.STATISTICS_AWAITED);
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypesTime(batchId, tsp, lastId, types, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Statistics Pending"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 4));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Remarks"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} firstDataRow = currentRow; headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) { Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getState(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); lastId = r.getId(); }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        int lastDataRow = currentRow -1; Row fr = sheet.getRow(firstDataRow); if (fr != null) { Cell rc = fr.createCell(4); rc.setCellValue("Statistics Pending"); rc.setCellStyle(remarksStyle); if (lastDataRow > firstDataRow) try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 4, 4)); } catch (Exception ignored) {} }
        return currentRow + 1;
    }

    private int addDeltaPendingSectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle, CellStyle remarksStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int firstDataRow = -1; int currentRow = startRow;
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypeTime(batchId, tsp, lastId, DiscrepancyType.DELTA_PENDING, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Delta Statistics Pending"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 6));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "State", "Alert Push Time", "Cell Count", "Subscriber Count", "Remarks"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} firstDataRow = currentRow; headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) { Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getState(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); createDataCell(dr,4,r.getCellCount(),dataStyle); createDataCell(dr,5,r.getSubscriberCount(),dataStyle); lastId = r.getId(); }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        int lastDataRow = currentRow -1; Row fr = sheet.getRow(firstDataRow); if (fr != null) { Cell rc = fr.createCell(6); rc.setCellValue("Delta Statistics Pending"); rc.setCellStyle(remarksStyle); if (lastDataRow > firstDataRow) try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 6, 6)); } catch (Exception ignored) {} }
        return currentRow + 1;
    }

    private int addDisseminationDelaySectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                      int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle, CellStyle remarksStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int firstDataRow = -1; int currentRow = startRow;
        List<DiscrepancyType> types = List.of(DiscrepancyType.PREFETCH_DURATION_MATRIX_BREACH, DiscrepancyType.TOTAL_DURATION_MATRIX_BREACH);
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypesTime(batchId, tsp, lastId, types, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Dissemination Delay"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 6));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Dissemination Duration", "Cell Count", "Remarks"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} firstDataRow = currentRow; headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) { Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getState(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); createDataCell(dr,4,formatDuration(r.getDisseminationDurationSeconds()),dataStyle); createDataCell(dr,5,r.getCellCount(),dataStyle); lastId = r.getId(); }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        int lastDataRow = currentRow -1; Row fr = sheet.getRow(firstDataRow); if (fr != null) { Cell rc = fr.createCell(6); rc.setCellValue("Dissemination Delay"); rc.setCellStyle(remarksStyle); if (lastDataRow > firstDataRow) try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 6, 6)); } catch (Exception ignored) {} }
        return currentRow + 1;
    }

    private int addInordinateRatioSectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                   int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int currentRow = startRow;
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypeTime(batchId, tsp, lastId, DiscrepancyType.INORDINATE_SUBSCRIBER_RATIO, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Inordinate Subscriber Count Ratio"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 7));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Report %", "TRAI %", "Deviation", "Remarks"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) { Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getState(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); createDataCell(dr,4,r.getActualValue(),dataStyle); createDataCell(dr,5,r.getExpectedValue(),dataStyle); createDataCell(dr,6,r.getDeviation(),dataStyle); createDataCell(dr,7,"Inordinate Ratio",dataStyle); lastId = r.getId(); }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        return currentRow + 1;
    }

    private int addZeroPrefetchSectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle, CellStyle remarksStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int firstDataRow = -1; int currentRow = startRow;
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypeTime(batchId, tsp, lastId, DiscrepancyType.DISSEMINATION_COMPLETED_ZERO_PREFETCH, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Dissemination Completed, Zero Pre-fetch"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 7));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "State/UT", "Alert Push Time", "Alert Total Subscriber Count", "Cell Count", "Subscriber Count", "Remarks"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} firstDataRow = currentRow; headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) { Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getState(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); createDataCell(dr,4,extractFromRelevantParams(r,"alertTotalSubscribers"),dataStyle); createDataCell(dr,5,r.getCellCount(),dataStyle); createDataCell(dr,6,r.getSubscriberCount(),dataStyle); lastId = r.getId(); }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        int lastDataRow = currentRow -1; Row fr = sheet.getRow(firstDataRow); if (fr != null) { Cell rc = fr.createCell(7); rc.setCellValue("Zero Pre-fetch"); rc.setCellStyle(remarksStyle); if (lastDataRow > firstDataRow) try { sheet.addMergedRegion(new CellRangeAddress(firstDataRow, lastDataRow, 7, 7)); } catch (Exception ignored) {} }
        return currentRow + 1;
    }

    private int addExpiredNonZeroSectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                  int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int currentRow = startRow;
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypeTime(batchId, tsp, lastId, DiscrepancyType.EXPIRED_NONZERO, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Expired Before Completion (total_expired / sms_count_expired > 0)"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 6));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "TSP", "Start Time", "End Time", "Expired Count", "capPlatform Remarks"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) { Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getTsp(),dataStyle); createDataCell(dr,3,formatDateTime(r.getAlertCreationTime()),dataStyle); createDataCell(dr,4,formatDateTime(extractFromRelevantParams(r,"end_time")),dataStyle); createDataCell(dr,5,r.getActualValue(),dataStyle); createDataCell(dr,6,r.getNote(),dataStyle); lastId = r.getId(); }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        return currentRow + 1;
    }

    private int addArithmeticMismatchSectionStreaming(Sheet sheet, Long batchId, String tsp, LocalDateTime start, LocalDateTime end,
                                                      int startRow, CellStyle sectionHeaderStyle, CellStyle columnHeaderStyle, CellStyle dataStyle) {
        long lastId = 0; int srNo = 1; boolean headerWritten = false; int currentRow = startRow;
        while (true) {
            List<DiscrepancyRecord> chunk = discrepancyRepository.findNextChunkByBatchTspTypeTime(batchId, tsp, lastId, DiscrepancyType.ARITHMETIC_MISMATCH, start, end, PageRequest.of(0, exportPageSize));
            if (chunk.isEmpty()) break;
            if (!headerWritten) {
                Row sh = sheet.createRow(currentRow++); Cell hc = sh.createCell(0); hc.setCellValue("Data Integrity — Arithmetic Mismatch (success+failure+expired != total_subscribers)"); hc.setCellStyle(sectionHeaderStyle); sheet.addMergedRegion(new CellRangeAddress(currentRow -1, currentRow -1, 0, 6));
                Row ch = sheet.createRow(currentRow++); String[] headers = {"S. No.", "Identifier", "TSP", "Actual (success+failure+expired)", "Expected (total_subscribers)", "Deviation", "Reason"}; for (int i=0;i<headers.length;i++){Cell c=ch.createCell(i); c.setCellValue(headers[i]); c.setCellStyle(columnHeaderStyle);} headerWritten = true;
            }
            for (DiscrepancyRecord r : chunk) { Row dr = sheet.createRow(currentRow++); createDataCell(dr,0,srNo++,dataStyle); createDataCell(dr,1,r.getAlertId(),dataStyle); createDataCell(dr,2,r.getTsp(),dataStyle); createDataCell(dr,3,r.getActualValue(),dataStyle); createDataCell(dr,4,r.getExpectedValue(),dataStyle); createDataCell(dr,5,r.getDeviation(),dataStyle); createDataCell(dr,6,r.getReason(),dataStyle); lastId = r.getId(); }
            if (chunk.size() < exportPageSize) break;
        }
        if (!headerWritten) return startRow;
        return currentRow + 1;
    }

    public String generateFilename(String tsp, LocalDateTime startDate, LocalDateTime endDate) {
        String start = startDate.format(FILENAME_DATE_FORMATTER).replace("_", " ");
        String end = endDate.format(FILENAME_DATE_FORMATTER).replace("_", " ");
        return tsp.replace(" ", "_") + "_Discrepancies_" + start + "_-_" + end + ".xlsx";
    }
}
