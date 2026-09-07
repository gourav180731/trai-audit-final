package com.audit.webapp.controller;

import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.repository.IngestionBatchRepository;
import com.audit.webapp.service.DashboardService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Map;

@Controller
@RequiredArgsConstructor
public class BatchCompareController {

    private final IngestionBatchRepository batchRepo;
    private final DashboardService dashboardService;

    @GetMapping("/compare")
    public String compare(@RequestParam(required = false) Long batchId1,
                          @RequestParam(required = false) Long batchId2,
                          Model model) {
        var batches = batchRepo.findTop10ByOrderByIngestionTimeDesc();
        model.addAttribute("batches", batches);

        IngestionBatch b1 = batchId1 != null ? batchRepo.findById(batchId1).orElse(null) : null;
        IngestionBatch b2 = batchId2 != null ? batchRepo.findById(batchId2).orElse(null) : null;
        // Default to two most recent if not specified
        if (b1 == null && batches.size() >= 1) b1 = batches.get(0);
        if (b2 == null && batches.size() >= 2) b2 = batches.get(1);

        model.addAttribute("batch1", b1);
        model.addAttribute("batch2", b2);
        if (b1 != null) {
            model.addAttribute("counts1", dashboardService.getCategoryWiseCount(b1.getId()));
            model.addAttribute("tsp1", dashboardService.getTspWiseCount(b1.getId()));
        }
        if (b2 != null) {
            model.addAttribute("counts2", dashboardService.getCategoryWiseCount(b2.getId()));
            model.addAttribute("tsp2", dashboardService.getTspWiseCount(b2.getId()));
        }
        model.addAttribute("batchId1", b1 != null ? b1.getId() : null);
        model.addAttribute("batchId2", b2 != null ? b2.getId() : null);
        return "batch-compare";
    }
}
