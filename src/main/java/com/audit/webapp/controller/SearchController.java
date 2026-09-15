package com.audit.webapp.controller;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.service.DiscrepancySearchService;
import com.audit.webapp.service.ReportExportService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import java.io.OutputStreamWriter;
import jakarta.servlet.http.HttpServletResponse;

import java.time.LocalDateTime;
import java.util.List;

@Controller
@RequiredArgsConstructor
public class SearchController {

    private final DiscrepancySearchService searchService;
    private final ReportExportService exportService;

    @GetMapping("/search")
    public String searchPage(Model model) {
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
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size,
            Model model) {

        DiscrepancySearchService.DiscrepancySearchCriteria criteria = buildCriteria(alertId, startDate, endDate, tsp, discrepancyType, state, district, alertAuthorizingAgency, severity, priority, disseminationStatus, feedbackStatus, status, minCellCount, maxCellCount, minSubscriberCount, maxSubscriberCount);

        size = Math.min(Math.max(size, 10), 200);
        Page<DiscrepancyRecord> results = searchService.search(criteria, PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "id")));

        model.addAttribute("results", results.getContent());
        model.addAttribute("resultCount", results.getTotalElements());
        model.addAttribute("searchPerformed", true);
        model.addAttribute("page", results);
        model.addAttribute("criteria", criteria);
        model.addAttribute("discrepancyTypes", DiscrepancyRecord.DiscrepancyType.values());
        model.addAttribute("statuses", DiscrepancyRecord.DiscrepancyStatus.values());
        model.addAttribute("tsps", new String[]{"Airtel", "BSNL", "MTNL", "Reliance Jio", "Vodafone Idea"});
        model.addAttribute("currentPage", page);
        model.addAttribute("pageSize", size);
        return "search";
    }

    @GetMapping("/search/export")
    public StreamingResponseBody exportFiltered(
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
            @RequestParam(defaultValue = "csv") String format,
            HttpServletResponse response) {

        DiscrepancySearchService.DiscrepancySearchCriteria criteria = buildCriteria(alertId, startDate, endDate, tsp, discrepancyType, state, district, alertAuthorizingAgency, severity, priority, disseminationStatus, feedbackStatus, status, minCellCount, maxCellCount, minSubscriberCount, maxSubscriberCount);

        // For export, stream via pagination to avoid OOM — cap at 200k rows per export to avoid browser timeout
        String filename = "filtered_report." + ("pdf".equalsIgnoreCase(format) ? "pdf" : "csv");
        String contentType = "pdf".equalsIgnoreCase(format) ? "application/pdf" : "text/csv";
        response.setHeader("Content-Disposition", "attachment; filename=\"" + filename + "\"");
        response.setContentType(contentType);

        return outputStream -> {
            int page = 0;
            int pageSize = 1000;
            boolean first = true;
            // For CSV we need to write header once; for PDF we collect first 400 and render
            if ("pdf".equalsIgnoreCase(format)) {
                // PDF: fetch first 400 via paginated search
                Page<DiscrepancyRecord> p = searchService.search(criteria, PageRequest.of(0, 400));
                byte[] pdf = exportService.generatePdf(p.getContent(), "Filtered Discrepancy Report — " + p.getTotalElements() + " total, showing " + p.getContent().size());
                outputStream.write(pdf);
            } else {
                // CSV streaming
                com.opencsv.CSVWriter writer = new com.opencsv.CSVWriter(new OutputStreamWriter(outputStream, java.nio.charset.StandardCharsets.UTF_8));
                writer.writeNext(new String[]{"ID","Alert ID","TSP","Discrepancy Type","Severity","Priority","Status","State","District","Authorizing Agency","Detection Time","Alert Creation Time","Event","Cell Count","Subscriber Count","SMS Count","Dissemination Duration (s)","Feedback Delay (s)","Actual Value","Expected Value","Deviation","Reason","Note","Relevant Parameters"});
                while (true) {
                    Page<DiscrepancyRecord> p = searchService.search(criteria, PageRequest.of(page, pageSize));
                    if (p.isEmpty()) break;
                    java.time.format.DateTimeFormatter fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
                    for (DiscrepancyRecord r : p.getContent()) {
                        writer.writeNext(new String[]{str(r.getId()), str(r.getAlertId()), str(r.getTsp()), str(r.getDiscrepancyType()), str(r.getSeverity()), str(r.getPriority()), str(r.getStatus()), str(r.getState()), str(r.getDistrict()), str(r.getAlertAuthorizingAgency()), r.getDetectionTime()!=null? r.getDetectionTime().format(fmt):"", str(r.getAlertCreationTime()), str(r.getEvent()), str(r.getCellCount()), str(r.getSubscriberCount()), str(r.getSmsCount()), str(r.getDisseminationDurationSeconds()), str(r.getFeedbackDelaySeconds()), str(r.getActualValue()), str(r.getExpectedValue()), str(r.getDeviation()), str(r.getReason()), str(r.getNote()), str(r.getRelevantParameters())});
                    }
                    writer.flush();
                    if (!p.hasNext()) break;
                    page++;
                    if (page > 200) break; // cap at 200k rows
                }
                writer.flush();
            }
        };
    }

    private DiscrepancySearchService.DiscrepancySearchCriteria buildCriteria(String alertId, String startDate, String endDate, String tsp, DiscrepancyRecord.DiscrepancyType discrepancyType, String state, String district, String alertAuthorizingAgency, String severity, String priority, String disseminationStatus, String feedbackStatus, DiscrepancyRecord.DiscrepancyStatus status, Long minCellCount, Long maxCellCount, Long minSubscriberCount, Long maxSubscriberCount) {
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
        if (startDate != null && !startDate.trim().isEmpty()) {
            criteria.setStartDate(LocalDateTime.parse(startDate + "T00:00:00"));
        }
        if (endDate != null && !endDate.trim().isEmpty()) {
            criteria.setEndDate(LocalDateTime.parse(endDate + "T23:59:59"));
        }
        return criteria;
    }
    private static String str(Object o){ return o==null?"":o.toString(); }
}
