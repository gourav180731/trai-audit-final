package com.audit.webapp.controller;

import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.audit.webapp.repository.IngestionBatchRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.stream.Collectors;

@Controller
@RequiredArgsConstructor
public class AnalyticsController {

    private final DiscrepancyRecordRepository discRepo;
    private final IngestionBatchRepository batchRepo;

    @GetMapping("/analytics")
    public String analytics(Model model) {
        var latest = batchRepo.findTopByStatusOrderByIngestionTimeDesc(com.audit.webapp.entity.IngestionBatch.ProcessingStatus.COMPLETED).orElse(null);
        model.addAttribute("latestBatch", latest);
        if (latest != null) {
            var byType = discRepo.countByTypeForBatch(latest.getId());
            var byTsp = discRepo.countByTspForBatch(latest.getId());
            var trend = discRepo.countByDateSince(LocalDateTime.now().minusDays(30));
            // Top alerts: group by alertId
            var topAlerts = discRepo.findByIngestionBatchId(latest.getId()).stream()
                    .collect(Collectors.groupingBy(r -> r.getAlertId(), Collectors.counting()))
                    .entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                    .limit(10)
                    .toList();
            model.addAttribute("byType", byType);
            model.addAttribute("byTsp", byTsp);
            model.addAttribute("trend", trend);
            model.addAttribute("topAlerts", topAlerts);
            long totalRows = latest.getTotalTspRowsProcessed() != null ? latest.getTotalTspRowsProcessed() : 1;
            double pct = latest.getTotalDiscrepancyInstances() != null ? (latest.getTotalDiscrepancyInstances() * 100.0 / totalRows) : 0;
            model.addAttribute("discrepancyPct", String.format("%.1f", pct));
        }
        model.addAttribute("recentBatches", batchRepo.findTop10ByOrderByIngestionTimeDesc());
        return "analytics";
    }
}
