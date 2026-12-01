package com.audit.webapp.controller;

import com.audit.webapp.dto.DatabaseConnectionProfile;
import com.audit.webapp.dto.DbConnectionTestResult;
import com.audit.webapp.entity.GeneratedReport;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.service.AuditReportService;
import com.audit.webapp.service.DirectDatabaseAuditService;
import com.audit.webapp.service.RealTimeAuditService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Primary Direct Database Connection & Real-Time Discrepancy Monitor Controller.
 * Allows direct connection to PostgreSQL (built-in or external) or MongoDB,
 * live schema/collection preview, immediate discrepancy scanning, and real-time SSE streaming.
 */
@Controller
@RequiredArgsConstructor
@Slf4j
public class DatabaseConnectController {

    private final DirectDatabaseAuditService directDbService;
    private final RealTimeAuditService realTimeService;
    private final AuditReportService auditService;

    @GetMapping("/db-connect")
    public String dbConnectPage(Model model) {
        DatabaseConnectionProfile active = directDbService.getActiveProfile();
        DbConnectionTestResult initialTest = directDbService.testConnection(active);
        model.addAttribute("activeProfile", active);
        model.addAttribute("initialTest", initialTest);
        model.addAttribute("realtimeStatus", realTimeService.buildStatusSnapshot());
        return "db-connect";
    }

    @PostMapping("/api/db/test")
    @ResponseBody
    public ResponseEntity<DbConnectionTestResult> testConnection(@RequestBody DatabaseConnectionProfile profile) {
        DbConnectionTestResult res = directDbService.testConnection(profile);
        return ResponseEntity.ok(res);
    }

    @PostMapping("/api/db/connect")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> connectAndActivate(
            @RequestBody DatabaseConnectionProfile profile,
            @RequestParam(defaultValue = "true") boolean runAuditNow) {
        Map<String, Object> resp = new LinkedHashMap<>();
        DbConnectionTestResult test = directDbService.testConnection(profile);
        resp.put("test", test);
        if (!test.isConnected()) {
            resp.put("activated", false);
            resp.put("error", test.getErrorMessage());
            return ResponseEntity.badRequest().body(resp);
        }

        directDbService.setActiveProfile(profile);
        realTimeService.resetBaselineMarker();
        resp.put("activated", true);
        resp.put("activeTarget", profile.describeTarget());
        resp.put("engine", profile.engineDisplayName());

        if (runAuditNow) {
            try {
                IngestionBatch batch = realTimeService.syncAndAuditNow("direct-db-connect");
                LocalDateTime repFrom = batch.getDateFrom() != null ? batch.getDateFrom() : batch.getIngestionTime().minusDays(7);
                LocalDateTime repTo = batch.getDateTo() != null ? batch.getDateTo() : batch.getIngestionTime();
                GeneratedReport gr = auditService.generateAndAudit(
                        batch.getId(), repFrom, repTo, batch.getTspFilter(), "direct-db-connect");
                resp.put("batchId", batch.getId());
                resp.put("reportId", gr.getId());
                resp.put("totalAlerts", batch.getTotalAlertsProcessed());
                resp.put("totalRows", batch.getTotalTspRowsProcessed());
                resp.put("totalDiscrepancies", batch.getTotalDiscrepancyInstances());
            } catch (Exception e) {
                log.error("Initial direct DB audit failed after connection activation", e);
                resp.put("auditError", e.getMessage());
            }
        }
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/api/db/audit-now")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> auditNow(
            @RequestParam(required = false) String triggeredBy,
            @RequestParam(defaultValue = "true") boolean generateReport) {
        Map<String, Object> resp = new LinkedHashMap<>();
        try {
            IngestionBatch batch = realTimeService.syncAndAuditNow(
                    triggeredBy != null && !triggeredBy.isBlank() ? triggeredBy : "realtime-manual-trigger");
            resp.put("success", true);
            resp.put("batchId", batch.getId());
            resp.put("totalAlerts", batch.getTotalAlertsProcessed());
            resp.put("totalRows", batch.getTotalTspRowsProcessed());
            resp.put("totalDiscrepancies", batch.getTotalDiscrepancyInstances());
            resp.put("alertsWithDiscrepancies", batch.getTotalAlertsWithDiscrepancies());
            resp.put("engine", directDbService.getActiveProfile().engineDisplayName());
            resp.put("target", directDbService.getActiveProfile().describeTarget());
            if (generateReport) {
                LocalDateTime repFrom = batch.getDateFrom() != null ? batch.getDateFrom() : batch.getIngestionTime().minusDays(7);
                LocalDateTime repTo = batch.getDateTo() != null ? batch.getDateTo() : batch.getIngestionTime();
                GeneratedReport gr = auditService.generateAndAudit(
                        batch.getId(), repFrom, repTo, batch.getTspFilter(), "realtime-sync");
                resp.put("reportId", gr.getId());
            }
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            resp.put("success", false);
            resp.put("error", e.getMessage());
            return ResponseEntity.internalServerError().body(resp);
        }
    }

    @GetMapping(value = "/api/realtime/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter realtimeStream() {
        return realTimeService.subscribe();
    }

    @GetMapping("/api/realtime/status")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> realtimeStatus() {
        return ResponseEntity.ok(realTimeService.buildStatusSnapshot());
    }

    @PostMapping("/api/realtime/config")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> configureRealtime(
            @RequestParam boolean enabled,
            @RequestParam(required = false) Integer intervalSeconds) {
        realTimeService.configure(enabled, intervalSeconds);
        return ResponseEntity.ok(realTimeService.buildStatusSnapshot());
    }
}
