package com.audit.webapp.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Configuration profile for connecting directly to a live audit database
 * (built-in PostgreSQL, external PostgreSQL, or MongoDB).
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DatabaseConnectionProfile {

    public enum DbEngineType {
        POSTGRESQL_BUILTIN,
        POSTGRESQL_EXTERNAL,
        MONGODB
    }

    @Builder.Default
    private DbEngineType engine = DbEngineType.POSTGRESQL_BUILTIN;

    @Builder.Default
    private String profileName = "Primary Local PostgreSQL (trai_audit)";

    // PostgreSQL fields
    @Builder.Default
    private String pgHost = "localhost";
    @Builder.Default
    private int pgPort = 5432;
    @Builder.Default
    private String pgDatabase = "trai_audit";
    @Builder.Default
    private String pgSchema = "dm";
    @Builder.Default
    private String pgTable = "t_tsp_sms_dissemination_statistics";
    private String pgBaselineTable;
    @Builder.Default
    private String pgUsername = "postgres";
    private String pgPassword;
    private String pgJdbcUrl;

    // MongoDB fields
    @Builder.Default
    private String mongoUri = "mongodb://localhost:27017";
    @Builder.Default
    private String mongoDatabase = "trai_audit";
    @Builder.Default
    private String mongoCollection = "t_tsp_sms_dissemination_statistics";
    private String mongoBaselineCollection;

    public String describeTarget() {
        if (engine == DbEngineType.MONGODB) {
            return String.format("MongoDB · %s.%s", safe(mongoDatabase, "trai_audit"), safe(mongoCollection, "t_tsp_sms_dissemination_statistics"));
        }
        if (engine == DbEngineType.POSTGRESQL_EXTERNAL) {
            return String.format("PostgreSQL (%s:%d/%s) · %s.%s",
                    safe(pgHost, "localhost"), pgPort, safe(pgDatabase, "trai_audit"),
                    safe(pgSchema, "dm"), safe(pgTable, "t_tsp_sms_dissemination_statistics"));
        }
        return "PostgreSQL (Built-in) · dm.t_tsp_sms_dissemination_statistics";
    }

    public String engineDisplayName() {
        return switch (engine) {
            case MONGODB -> "MongoDB";
            case POSTGRESQL_EXTERNAL -> "PostgreSQL (External)";
            case POSTGRESQL_BUILTIN -> "PostgreSQL (Live DB)";
        };
    }

    public String resolvedPgJdbcUrl() {
        if (pgJdbcUrl != null && !pgJdbcUrl.isBlank()) {
            return pgJdbcUrl.trim();
        }
        return String.format("jdbc:postgresql://%s:%d/%s",
                safe(pgHost, "localhost"), pgPort > 0 ? pgPort : 5432, safe(pgDatabase, "trai_audit"));
    }

    private static String safe(String v, String def) {
        return (v != null && !v.isBlank()) ? v.trim() : def;
    }
}
