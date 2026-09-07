package com.audit.webapp.controller;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.service.DiscrepancySearchService;
import com.audit.webapp.service.ReportExportService;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * Controller for search and filtering functionality
 */
@Controller
@RequiredArgsConstructor
public class SearchController {

    private final DiscrepancySearchService searchService;
    private final ReportExportService exportService;

    @GetMapping("/search")
    public String searchPage(Model model) {
        // Add enums for dropdown options
        model.addAttribute("discrepancyTypes", DiscrepancyRecord.DiscrepancyType.values());
        model.addAttribute("statuses", DiscrepancyRecord.DiscrepancyStatus.values());
        model.addAttribute("tsps", new String[]{"Airtel", "BSNL", "MTNL", "Reliance Jio", "Vodafone Idea"});
        model.addAttribute("searchPerformed", false);
        model.addAttribute("results", List.of());
        model.addAttribute("resultCount", 0);
        return "search";
    }

    @PostMapping("/search")
    public String search(
            @RequestParam(required = false) String alertId,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(required = false) String tsp,
            @RequestParam(required = false) DiscrepancyRecord.DiscrepancyType discrepancyType,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String district,
            @RequestParam(required = false) String alertAuthorizingAgency,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String priority,
            @RequestParam(required = false) String disseminationStatus,
            @RequestParam(required = false) String feedbackStatus,
            @RequestParam(required = false) DiscrepancyRecord.DiscrepancyStatus status,
            @RequestParam(required = false) Long minCellCount,
            @RequestParam(required = false) Long maxCellCount,
            @RequestParam(required = false) Long minSubscriberCount,
            @RequestParam(required = false) Long maxSubscriberCount,
            Model model) {

        DiscrepancySearchService.DiscrepancySearchCriteria criteria = new DiscrepancySearchService.DiscrepancySearchCriteria();
        criteria.setAlertId(alertId);
        criteria.setTsp(tsp);
        criteria.setDiscrepancyType(discrepancyType);
        criteria.setState(state);
        criteria.setDistrict(district);
        criteria.setAlertAuthorizingAgency(alertAuthorizingAgency);
        criteria.setSeverity(severity);
        criteria.setPriority(priority);
        criteria.setDisseminationStatus(disseminationStatus);
        criteria.setFeedbackStatus(feedbackStatus);
        criteria.setStatus(status);
        criteria.setMinCellCount(minCellCount);
        criteria.setMaxCellCount(maxCellCount);
        criteria.setMinSubscriberCount(minSubscriberCount);
        criteria.setMaxSubscriberCount(maxSubscriberCount);

        // Parse dates
        if (startDate != null && !startDate.trim().isEmpty()) {
            criteria.setStartDate(LocalDateTime.parse(startDate + "T00:00:00"));
        }
        if (endDate != null && !endDate.trim().isEmpty()) {
            criteria.setEndDate(LocalDateTime.parse(endDate + "T23:59:59"));
        }

        List<DiscrepancyRecord> results = searchService.search(criteria);

        model.addAttribute("results", results);
        model.addAttribute("resultCount", results.size());
        model.addAttribute("searchPerformed", true);
        
        // Keep search form populated
        model.addAttribute("criteria", criteria);
        model.addAttribute("discrepancyTypes", DiscrepancyRecord.DiscrepancyType.values());
        model.addAttribute("statuses", DiscrepancyRecord.DiscrepancyStatus.values());
        model.addAttribute("tsps", new String[]{"Airtel", "BSNL", "MTNL", "Reliance Jio", "Vodafone Idea"});

        return "search";
    }

    @GetMapping("/search/export")
    public ResponseEntity<ByteArrayResource> exportFiltered(
            @RequestParam(required = false) String alertId,
            @RequestParam(required = false) String startDate,
            @RequestParam(required = false) String endDate,
            @RequestParam(required = false) String tsp,
            @RequestParam(required = false) DiscrepancyRecord.DiscrepancyType discrepancyType,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String district,
            @RequestParam(required = false) String alertAuthorizingAgency,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String priority,
            @RequestParam(required = false) String disseminationStatus,
            @RequestParam(required = false) String feedbackStatus,
            @RequestParam(required = false) DiscrepancyRecord.DiscrepancyStatus status,
            @RequestParam(required = false) Long minCellCount,
            @RequestParam(required = false) Long maxCellCount,
            @RequestParam(required = false) Long minSubscriberCount,
            @RequestParam(required = false) Long maxSubscriberCount,
            @RequestParam(defaultValue = "csv") String format) {

        DiscrepancySearchService.DiscrepancySearchCriteria criteria = new DiscrepancySearchService.DiscrepancySearchCriteria();
        criteria.setAlertId(alertId);
        criteria.setTsp(tsp);
        criteria.setDiscrepancyType(discrepancyType);
        criteria.setState(state);
        criteria.setDistrict(district);
        criteria.setAlertAuthorizingAgency(alertAuthorizingAgency);
        criteria.setSeverity(severity);
        criteria.setPriority(priority);
        criteria.setDisseminationStatus(disseminationStatus);
        criteria.setFeedbackStatus(feedbackStatus);
        criteria.setStatus(status);
        criteria.setMinCellCount(minCellCount);
        criteria.setMaxCellCount(maxCellCount);
        criteria.setMinSubscriberCount(minSubscriberCount);
        criteria.setMaxSubscriberCount(maxSubscriberCount);
        if (startDate != null && !startDate.trim().isEmpty()) criteria.setStartDate(LocalDateTime.parse(startDate + "T00:00:00"));
        if (endDate != null && !endDate.trim().isEmpty()) criteria.setEndDate(LocalDateTime.parse(endDate + "T23:59:59"));

        List<DiscrepancyRecord> results = searchService.search(criteria);
        if (results.isEmpty()) {
            return ResponseEntity.noContent().build();
        }
        try {
            if ("pdf".equalsIgnoreCase(format)) {
                byte[] pdf = exportService.generatePdf(results, "Filtered Discrepancy Report — " + results.size() + " records");
                return ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"filtered_report.pdf\"")
                        .contentType(MediaType.parseMediaType("application/pdf"))
                        .contentLength(pdf.length)
                        .body(new ByteArrayResource(pdf));
            } else {
                byte[] csv = exportService.generateCsv(results);
                return ResponseEntity.ok()
                        .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"filtered_report.csv\"")
                        .contentType(MediaType.parseMediaType("text/csv"))
                        .contentLength(csv.length)
                        .body(new ByteArrayResource(csv));
            }
        } catch (Exception e) {
            return ResponseEntity.internalServerError().build();
        }
    }
}
