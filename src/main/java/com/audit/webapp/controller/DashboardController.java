package com.audit.webapp.controller;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.service.DashboardService;
import com.audit.webapp.service.DiscrepancySearchService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@Controller
@RequiredArgsConstructor
public class DashboardController {

    private final DashboardService dashboardService;
    private final DiscrepancySearchService searchService;

    @GetMapping("/")
    public String dashboard() {
        return "redirect:/live";
    }

    @GetMapping("/category/{type}")
    public String categoryDetails(@PathVariable DiscrepancyRecord.DiscrepancyType type,
                                   @RequestParam(required = false) Long batchId,
                                   @RequestParam(defaultValue = "0") int page,
                                   @RequestParam(defaultValue = "50") int size,
                                   Model model) {
        if (batchId == null) {
            IngestionBatch latest = dashboardService.getLatestCompletedBatch();
            if (latest != null) batchId = latest.getId();
        }
        size = Math.min(Math.max(size, 10), 200);
        Page<DiscrepancyRecord> records = searchService.findByTypeAndBatchPaged(type, batchId, PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "id")));
        model.addAttribute("discrepancyType", type);
        model.addAttribute("records", records.getContent());
        model.addAttribute("page", records);
        model.addAttribute("batchId", batchId);
        model.addAttribute("currentPage", page);
        model.addAttribute("pageSize", size);
        return "category-detail";
    }

    @GetMapping("/alert/{alertId}")
    public String alertDetails(@PathVariable String alertId, Model model) {
        List<DiscrepancyRecord> records = searchService.findByAlertId(alertId);
        model.addAttribute("alertId", alertId);
        model.addAttribute("records", records);
        Map<String, List<DiscrepancyRecord>> byTsp = dashboardService.groupByTsp(records);
        model.addAttribute("recordsByTsp", byTsp);
        return "alert-detail";
    }

    @GetMapping("/discrepancy/{id}")
    public String discrepancyDetail(@PathVariable Long id, Model model) {
        DiscrepancyRecord record = searchService.findById(id);
        model.addAttribute("record", record);
        return "discrepancy-detail";
    }
}
