package com.audit.webapp.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

/**
 * Result of testing or inspecting a direct PostgreSQL or MongoDB connection.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DbConnectionTestResult {
    private boolean connected;
    private String engine;
    private String target;
    private String serverVersion;
    private long latencyMs;
    private long recordCount;
    private String errorMessage;
    private List<Map<String, Object>> sampleRows;
}
