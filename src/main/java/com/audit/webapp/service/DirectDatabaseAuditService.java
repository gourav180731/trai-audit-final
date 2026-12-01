package com.audit.webapp.service;

import com.audit.webapp.dto.DatabaseConnectionProfile;
import com.audit.webapp.dto.DatabaseConnectionProfile.DbEngineType;
import com.audit.webapp.dto.DbConnectionTestResult;
import com.audit.webapp.dto.DiscrepancyRow;
import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.IngestionBatch;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import com.audit.webapp.repository.IngestionBatchRepository;
import com.audit.webapp.util.TspNormalizer;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.*;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Direct Database Connection & Audit Service.
 * Connects directly to PostgreSQL (built-in or external) or MongoDB (no manual file upload needed),
 * tests live connectivity, previews records, detects real-time changes, and executes all TRAI checks.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class DirectDatabaseAuditService {

    private static final Pattern SAFE_IDENTIFIER = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");

    private final JdbcTemplate builtinJdbc;
    private final LiveDiscrepancyService liveDiscrepancyService;
    private final AuditCheckEvaluator evaluator;
    private final IngestionBatchRepository batchRepo;
    private final DiscrepancyRecordRepository discrepancyRepo;
    private final DiscrepancyChunkPersister chunkPersister;

    private final AtomicReference<DatabaseConnectionProfile> activeProfile =
            new AtomicReference<>(DatabaseConnectionProfile.builder().build());

    public DatabaseConnectionProfile getActiveProfile() {
        return activeProfile.get();
    }

    public void setActiveProfile(DatabaseConnectionProfile profile) {
        if (profile != null) {
            activeProfile.set(profile);
            log.info("Active audit database switched to: {} ({})", profile.engineDisplayName(), profile.describeTarget());
        }
    }

    /**
     * Test connectivity and preview sample rows from PostgreSQL or MongoDB.
     */
    public DbConnectionTestResult testConnection(DatabaseConnectionProfile profile) {
        long start = System.currentTimeMillis();
        if (profile == null) {
            return DbConnectionTestResult.builder()
                    .connected(false)
                    .errorMessage("No database connection profile supplied.")
                    .build();
        }
        return switch (profile.getEngine()) {
            case POSTGRESQL_BUILTIN -> testBuiltinPostgres(profile, start);
            case POSTGRESQL_EXTERNAL -> testExternalPostgres(profile, start);
            case MONGODB -> testMongoDb(profile, start);
        };
    }

    /**
     * Run full TRAI discrepancy audit directly against the given profile (PostgreSQL or MongoDB).
     */
    public IngestionBatch runDirectAudit(
            DatabaseConnectionProfile profile,
            LocalDateTime from,
            LocalDateTime to,
            String tspFilter,
            String triggeredBy) {

        DatabaseConnectionProfile effective = profile != null ? profile : activeProfile.get();
        if (effective.getEngine() == DbEngineType.POSTGRESQL_BUILTIN) {
            return liveDiscrepancyService.runLiveChecks(from, to, tspFilter, triggeredBy);
        }

        IngestionBatch batch = IngestionBatch.builder()
                .ingestionTime(LocalDateTime.now())
                .warningReportFilename(effective.describeTarget())
                .traiBaselineFilename(hasBaselineConfig(effective)
                        ? "DB_BASELINE:" + baselineTargetLabel(effective)
                        : "TRAI_NATIONAL_BASELINE")
                .dateFrom(from)
                .dateTo(to)
                .tspFilter(tspFilter)
                .status(IngestionBatch.ProcessingStatus.PROCESSING)
                .triggeredBy(triggeredBy)
                .build();
        batch = batchRepo.save(batch);

        try {
            List<DiscrepancyRow> rows = fetchSourceRows(effective, from, to);
            Map<String, Double> baseline = fetchBaselineShares(effective);

            AuditCheckEvaluator.EvaluationSummary summary =
                    evaluator.evaluate(rows, tspFilter, batch.getId(), baseline);

            List<DiscrepancyRecord> records = summary.records();
            if (!records.isEmpty()) {
                chunkPersister.persistChunk(records);
            }

            long persisted = discrepancyRepo.countByIngestionBatchId(batch.getId());
            Long distinctAlerts = discrepancyRepo.countDistinctAlertsByBatchId(batch.getId());
            evaluator.applySummaryToBatch(batch, summary, persisted, distinctAlerts);
            batch.setStatus(IngestionBatch.ProcessingStatus.COMPLETED);
            batchRepo.save(batch);

            log.info("Direct DB audit [{}] completed batch {}: {} alerts, {} rows, {} discrepancies",
                    effective.engineDisplayName(), batch.getId(),
                    summary.totalAlerts(), summary.totalRows(), persisted);
            return batch;
        } catch (Exception e) {
            log.error("Direct DB audit failed for {}", effective.describeTarget(), e);
            batch.setStatus(IngestionBatch.ProcessingStatus.FAILED);
            batch.setErrorMessage(e.getMessage());
            batchRepo.save(batch);
            throw new RuntimeException("Direct database audit failed: " + e.getMessage(), e);
        }
    }

    /**
     * Lightweight probe used by RealTimeAuditService to detect new records in real time.
     */
    public record SourceProbe(boolean healthy, long recordCount, String latestMarker, String error) {}

    public SourceProbe probeSource(DatabaseConnectionProfile profile) {
        DatabaseConnectionProfile effective = profile != null ? profile : activeProfile.get();
        try {
            return switch (effective.getEngine()) {
                case POSTGRESQL_BUILTIN -> {
                    Long cnt = builtinJdbc.queryForObject("SELECT COUNT(*) FROM dm.t_tsp_sms_dissemination_statistics", Long.class);
                    Object maxId = builtinJdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM dm.t_tsp_sms_dissemination_statistics", Object.class);
                    yield new SourceProbe(true, cnt != null ? cnt : 0L, String.valueOf(maxId), null);
                }
                case POSTGRESQL_EXTERNAL -> {
                    String qualified = safeQualifiedPgTable(effective.getPgSchema(), effective.getPgTable());
                    try (Connection conn = openPgConnection(effective);
                         Statement st = conn.createStatement();
                         ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + qualified)) {
                        long cnt = rs.next() ? rs.getLong(1) : 0L;
                        yield new SourceProbe(true, cnt, String.valueOf(cnt), null);
                    }
                }
                case MONGODB -> {
                    try (MongoClient client = createMongoClient(effective.getMongoUri())) {
                        MongoDatabase db = client.getDatabase(safeStr(effective.getMongoDatabase(), "trai_audit"));
                        MongoCollection<Document> col = db.getCollection(safeStr(effective.getMongoCollection(), "t_tsp_sms_dissemination_statistics"));
                        long cnt = col.countDocuments();
                        Document latest = col.find().sort(new Document("_id", -1)).first();
                        String marker = latest != null ? String.valueOf(latest.get("_id")) + ":" + cnt : String.valueOf(cnt);
                        yield new SourceProbe(true, cnt, marker, null);
                    }
                }
            };
        } catch (Exception e) {
            return new SourceProbe(false, 0L, null, e.getMessage());
        }
    }

    /**
     * Fetch up to `limit` sample rows directly from the active or specified DB profile.
     */
    public List<Map<String, Object>> previewRows(DatabaseConnectionProfile profile, int limit) {
        DbConnectionTestResult res = testConnection(profile);
        if (!res.isConnected() || res.getSampleRows() == null) {
            return List.of();
        }
        return res.getSampleRows().stream().limit(limit).toList();
    }

    // ------------------------------------------------------------------
    // PostgreSQL (Built-in & External)
    // ------------------------------------------------------------------

    private DbConnectionTestResult testBuiltinPostgres(DatabaseConnectionProfile profile, long startMs) {
        try {
            String version = builtinJdbc.queryForObject("SELECT version()", String.class);
            Long count = builtinJdbc.queryForObject("SELECT COUNT(*) FROM dm.t_tsp_sms_dissemination_statistics", Long.class);
            List<Map<String, Object>> samples = builtinJdbc.queryForList(
                    "SELECT id, identifier, tsp_name, status, start_time, end_time, total_cell_count, total_subscribers, total_expired " +
                            "FROM dm.t_tsp_sms_dissemination_statistics ORDER BY id DESC LIMIT 5");
            return DbConnectionTestResult.builder()
                    .connected(true)
                    .engine("PostgreSQL (Built-in Live DB)")
                    .target(profile.describeTarget())
                    .serverVersion(shortenVersion(version))
                    .latencyMs(System.currentTimeMillis() - startMs)
                    .recordCount(count != null ? count : 0L)
                    .sampleRows(stringifyValues(samples))
                    .build();
        } catch (Exception e) {
            return DbConnectionTestResult.builder()
                    .connected(false)
                    .engine("PostgreSQL (Built-in Live DB)")
                    .target(profile.describeTarget())
                    .latencyMs(System.currentTimeMillis() - startMs)
                    .errorMessage(e.getMessage())
                    .build();
        }
    }

    private DbConnectionTestResult testExternalPostgres(DatabaseConnectionProfile profile, long startMs) {
        try (Connection conn = openPgConnection(profile)) {
            String qualified = safeQualifiedPgTable(profile.getPgSchema(), profile.getPgTable());
            String version = "";
            long count = 0L;
            List<Map<String, Object>> samples = new ArrayList<>();

            try (Statement st = conn.createStatement()) {
                try (ResultSet rs = st.executeQuery("SELECT version()")) {
                    if (rs.next()) version = rs.getString(1);
                }
                try (ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + qualified)) {
                    if (rs.next()) count = rs.getLong(1);
                }
                try (ResultSet rs = st.executeQuery("SELECT * FROM " + qualified + " LIMIT 5")) {
                    samples = resultSetToList(rs);
                }
            }
            return DbConnectionTestResult.builder()
                    .connected(true)
                    .engine("PostgreSQL (External Direct)")
                    .target(profile.describeTarget())
                    .serverVersion(shortenVersion(version))
                    .latencyMs(System.currentTimeMillis() - startMs)
                    .recordCount(count)
                    .sampleRows(stringifyValues(samples))
                    .build();
        } catch (Exception e) {
            return DbConnectionTestResult.builder()
                    .connected(false)
                    .engine("PostgreSQL (External Direct)")
                    .target(profile.describeTarget())
                    .latencyMs(System.currentTimeMillis() - startMs)
                    .errorMessage(e.getMessage())
                    .build();
        }
    }

    private Connection openPgConnection(DatabaseConnectionProfile profile) throws SQLException {
        Properties props = new Properties();
        if (profile.getPgUsername() != null) props.setProperty("user", profile.getPgUsername().trim());
        if (profile.getPgPassword() != null) props.setProperty("password", profile.getPgPassword());
        props.setProperty("connectTimeout", "5");
        props.setProperty("socketTimeout", "15");
        return DriverManager.getConnection(profile.resolvedPgJdbcUrl(), props);
    }

    private List<DiscrepancyRow> fetchExternalPgRows(DatabaseConnectionProfile profile, LocalDateTime from, LocalDateTime to) throws SQLException {
        String qualified = safeQualifiedPgTable(profile.getPgSchema(), profile.getPgTable());
        List<DiscrepancyRow> rows = new ArrayList<>();
        try (Connection conn = openPgConnection(profile);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM " + qualified)) {
            ResultSetMetaData meta = rs.getMetaData();
            int colCount = meta.getColumnCount();
            long syntheticId = 1L;
            while (rs.next()) {
                Map<String, Object> map = new LinkedHashMap<>();
                for (int i = 1; i <= colCount; i++) {
                    map.put(meta.getColumnLabel(i).toLowerCase(Locale.ROOT), rs.getObject(i));
                }
                DiscrepancyRow row = mapGenericMapToRow(map, syntheticId++);
                if (withinDateWindow(row, from, to)) {
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    // ------------------------------------------------------------------
    // MongoDB Direct Connection
    // ------------------------------------------------------------------

    private DbConnectionTestResult testMongoDb(DatabaseConnectionProfile profile, long startMs) {
        try (MongoClient client = createMongoClient(profile.getMongoUri())) {
            String dbName = safeStr(profile.getMongoDatabase(), "trai_audit");
            String colName = safeStr(profile.getMongoCollection(), "t_tsp_sms_dissemination_statistics");

            MongoDatabase db = client.getDatabase(dbName);
            Document buildInfo = db.runCommand(new Document("buildInfo", 1));
            String version = "MongoDB " + buildInfo.getString("version");

            MongoCollection<Document> col = db.getCollection(colName);
            long count = col.countDocuments();

            List<Map<String, Object>> samples = new ArrayList<>();
            for (Document doc : col.find().limit(5)) {
                Map<String, Object> flat = new LinkedHashMap<>();
                flat.put("_id", String.valueOf(doc.get("_id")));
                for (String key : doc.keySet()) {
                    if (!"_id".equals(key)) {
                        flat.put(key, doc.get(key));
                    }
                }
                samples.add(flat);
            }

            return DbConnectionTestResult.builder()
                    .connected(true)
                    .engine("MongoDB (Direct)")
                    .target(profile.describeTarget())
                    .serverVersion(version)
                    .latencyMs(System.currentTimeMillis() - startMs)
                    .recordCount(count)
                    .sampleRows(stringifyValues(samples))
                    .build();
        } catch (Exception e) {
            return DbConnectionTestResult.builder()
                    .connected(false)
                    .engine("MongoDB (Direct)")
                    .target(profile.describeTarget())
                    .latencyMs(System.currentTimeMillis() - startMs)
                    .errorMessage(e.getMessage())
                    .build();
        }
    }

    private MongoClient createMongoClient(String uri) {
        String effectiveUri = safeStr(uri, "mongodb://localhost:27017");
        MongoClientSettings settings = MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString(effectiveUri))
                .applyToClusterSettings(b -> b.serverSelectionTimeout(5, TimeUnit.SECONDS))
                .applyToSocketSettings(b -> {
                    b.connectTimeout(5, TimeUnit.SECONDS);
                    b.readTimeout(15, TimeUnit.SECONDS);
                })
                .build();
        return MongoClients.create(settings);
    }

    private List<DiscrepancyRow> fetchMongoRows(DatabaseConnectionProfile profile, LocalDateTime from, LocalDateTime to) {
        List<DiscrepancyRow> rows = new ArrayList<>();
        try (MongoClient client = createMongoClient(profile.getMongoUri())) {
            MongoDatabase db = client.getDatabase(safeStr(profile.getMongoDatabase(), "trai_audit"));
            MongoCollection<Document> col = db.getCollection(safeStr(profile.getMongoCollection(), "t_tsp_sms_dissemination_statistics"));
            long syntheticId = 1L;
            for (Document doc : col.find()) {
                Map<String, Object> normalized = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : doc.entrySet()) {
                    normalized.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
                }
                DiscrepancyRow row = mapGenericMapToRow(normalized, syntheticId++);
                if (withinDateWindow(row, from, to)) {
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    // ------------------------------------------------------------------
    // Shared Fetch & Mapping Helpers
    // ------------------------------------------------------------------

    public List<DiscrepancyRow> fetchSourceRows(DatabaseConnectionProfile profile, LocalDateTime from, LocalDateTime to) throws SQLException {
        return switch (profile.getEngine()) {
            case MONGODB -> fetchMongoRows(profile, from, to);
            case POSTGRESQL_EXTERNAL -> fetchExternalPgRows(profile, from, to);
            case POSTGRESQL_BUILTIN -> {
                List<Map<String, Object>> raw = builtinJdbc.queryForList("SELECT * FROM dm.t_tsp_sms_dissemination_statistics");
                List<DiscrepancyRow> out = new ArrayList<>();
                long idx = 1L;
                for (Map<String, Object> m : raw) {
                    DiscrepancyRow row = mapGenericMapToRow(lowerKeys(m), idx++);
                    if (withinDateWindow(row, from, to)) {
                        out.add(row);
                    }
                }
                yield out;
            }
        };
    }

    private Map<String, Double> fetchBaselineShares(DatabaseConnectionProfile profile) {
        if (!hasBaselineConfig(profile)) {
            return AuditCheckEvaluator.DEFAULT_TRAI_BASELINE_SHARES;
        }
        Map<String, Double> loaded = new LinkedHashMap<>();
        try {
            if (profile.getEngine() == DbEngineType.MONGODB && profile.getMongoBaselineCollection() != null && !profile.getMongoBaselineCollection().isBlank()) {
                try (MongoClient client = createMongoClient(profile.getMongoUri())) {
                    MongoDatabase db = client.getDatabase(safeStr(profile.getMongoDatabase(), "trai_audit"));
                    MongoCollection<Document> col = db.getCollection(profile.getMongoBaselineCollection().trim());
                    for (Document doc : col.find()) {
                        Map<String, Object> m = lowerKeys(doc);
                        String tsp = str(firstNonNull(m, "tsp_name", "tspname", "tsp", "operator"));
                        Double share = toDouble(firstNonNull(m, "share_pct", "sharepct", "share", "baseline_pct", "percentage"));
                        if (tsp != null && share != null) {
                            loaded.put(TspNormalizer.normalizedKey(tsp), share);
                        }
                    }
                }
            } else if (profile.getEngine() == DbEngineType.POSTGRESQL_EXTERNAL && profile.getPgBaselineTable() != null && !profile.getPgBaselineTable().isBlank()) {
                String qualified = safeQualifiedPgTable(profile.getPgSchema(), profile.getPgBaselineTable());
                try (Connection conn = openPgConnection(profile);
                     Statement st = conn.createStatement();
                     ResultSet rs = st.executeQuery("SELECT * FROM " + qualified)) {
                    for (Map<String, Object> row : resultSetToList(rs)) {
                        Map<String, Object> m = lowerKeys(row);
                        String tsp = str(firstNonNull(m, "tsp_name", "tspname", "tsp", "operator"));
                        Double share = toDouble(firstNonNull(m, "share_pct", "sharepct", "share", "baseline_pct", "percentage"));
                        if (tsp != null && share != null) {
                            loaded.put(TspNormalizer.normalizedKey(tsp), share);
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("Failed to read custom DB baseline table/collection ({}); falling back to TRAI national baseline.", e.getMessage());
        }
        return loaded.isEmpty() ? AuditCheckEvaluator.DEFAULT_TRAI_BASELINE_SHARES : loaded;
    }

    /**
     * Maps both snake_case (PostgreSQL `dm` schema) and camelCase (MongoDB JSON documents) fields cleanly.
     */
    public DiscrepancyRow mapGenericMapToRow(Map<String, Object> m, long fallbackId) {
        Long id = toLong(firstNonNull(m, "id", "row_id", "rowid"));
        if (id == null) id = fallbackId;

        String tspName = str(firstNonNull(m, "tsp_name", "tspname", "tsp", "operator"));
        return DiscrepancyRow.builder()
                .sourceRowId(id)
                .identifier(str(firstNonNull(m, "identifier", "alert_id", "alertid")))
                .tspName(tspName)
                .tspNameCanonical(TspNormalizer.canonical(tspName))
                .status(str(firstNonNull(m, "status", "dissemination_status", "disseminationstatus")))
                .startTime(toLDT(firstNonNull(m, "start_time", "starttime")))
                .endTime(toLDT(firstNonNull(m, "end_time", "endtime")))
                .entryTime(toLDT(firstNonNull(m, "entry_time", "entrytime", "created_at", "createdat")))
                .totalSubscribers(toLong(firstNonNull(m, "total_subscribers", "totalsubscribers", "subscriber_count", "subscribercount")))
                .totalCellCount(toLong(firstNonNull(m, "total_cell_count", "totalcellcount", "cell_count", "cellcount")))
                .remarksByCapplatform(str(firstNonNull(m, "remarks_by_capplatform", "remarksbycapplatform", "area_description")))
                .remarksByTsp(str(firstNonNull(m, "remarks_by_tsp", "remarksbytsp")))
                .response1ReceivedTimestamp(toLDT(firstNonNull(m, "response1_received_timestamp", "response1receivedtimestamp", "response1")))
                .response2ReceivedTimestamp(toLDT(firstNonNull(m, "response2_received_timestamp", "response2receivedtimestamp", "response2")))
                .deltaReceived(str(firstNonNull(m, "delta_received", "deltareceived")))
                .prefetchStartTime(toLDT(firstNonNull(m, "prefetch_start_time", "prefetchstarttime")))
                .prefetchEndTime(toLDT(firstNonNull(m, "prefetch_end_time", "prefetchendtime")))
                .prefetchTotalSubscribers(toLong(firstNonNull(m, "prefetch_total_subscribers", "prefetchtotalsubscribers")))
                .totalDeliverySuccess(toLong(firstNonNull(m, "total_delivery_success", "totaldeliverysuccess")))
                .totalDeliveryFailure(toLong(firstNonNull(m, "total_delivery_failure", "totaldeliveryfailure")))
                .totalExpired(toLong(firstNonNull(m, "total_expired", "totalexpired")))
                .smsCountSuccess(toLong(firstNonNull(m, "sms_count_success", "smscountsuccess", "sms_count")))
                .smsCountExpired(toLong(firstNonNull(m, "sms_count_expired", "smscountexpired")))
                .build();
    }

    private static boolean withinDateWindow(DiscrepancyRow row, LocalDateTime from, LocalDateTime to) {
        if (from == null && to == null) return true;
        LocalDateTime ref = row.getStartTime() != null ? row.getStartTime() : row.getEntryTime();
        if (ref == null) return from == null && to == null;
        if (from != null && ref.isBefore(from)) return false;
        if (to != null && ref.isAfter(to)) return false;
        return true;
    }

    private static String safeQualifiedPgTable(String schema, String table) {
        String s = safeStr(schema, "dm");
        String t = safeStr(table, "t_tsp_sms_dissemination_statistics");
        if (!SAFE_IDENTIFIER.matcher(s).matches() || !SAFE_IDENTIFIER.matcher(t).matches()) {
            throw new IllegalArgumentException("Invalid PostgreSQL schema/table name. Only alphanumeric and underscore characters are allowed.");
        }
        return s + "." + t;
    }

    private static boolean hasBaselineConfig(DatabaseConnectionProfile profile) {
        if (profile.getEngine() == DbEngineType.MONGODB) {
            return profile.getMongoBaselineCollection() != null && !profile.getMongoBaselineCollection().isBlank();
        }
        if (profile.getEngine() == DbEngineType.POSTGRESQL_EXTERNAL) {
            return profile.getPgBaselineTable() != null && !profile.getPgBaselineTable().isBlank();
        }
        return false;
    }

    private static String baselineTargetLabel(DatabaseConnectionProfile profile) {
        return profile.getEngine() == DbEngineType.MONGODB
                ? profile.getMongoBaselineCollection()
                : profile.getPgBaselineTable();
    }

    private static List<Map<String, Object>> resultSetToList(ResultSet rs) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int cols = meta.getColumnCount();
        List<Map<String, Object>> rows = new ArrayList<>();
        while (rs.next()) {
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= cols; i++) {
                row.put(meta.getColumnLabel(i), rs.getObject(i));
            }
            rows.add(row);
        }
        return rows;
    }

    private static List<Map<String, Object>> stringifyValues(List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> clean = new LinkedHashMap<>();
            r.forEach((k, v) -> clean.put(k, v != null ? v.toString() : null));
            out.add(clean);
        }
        return out;
    }

    private static Map<String, Object> lowerKeys(Map<String, Object> in) {
        Map<String, Object> out = new LinkedHashMap<>();
        in.forEach((k, v) -> {
            if (k != null) out.put(k.toLowerCase(Locale.ROOT), v);
        });
        return out;
    }

    private static Object firstNonNull(Map<String, Object> m, String... keys) {
        for (String k : keys) {
            Object v = m.get(k);
            if (v != null) return v;
        }
        return null;
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static Long toLong(Object o) {
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        try {
            return Long.parseLong(o.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static Double toDouble(Object o) {
        if (o == null) return null;
        if (o instanceof Decimal128 d) return d.doubleValue();
        if (o instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(o.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static LocalDateTime toLDT(Object o) {
        if (o == null) return null;
        if (o instanceof LocalDateTime ldt) return ldt;
        if (o instanceof Timestamp ts) return ts.toLocalDateTime();
        if (o instanceof java.util.Date d) {
            return LocalDateTime.ofInstant(Instant.ofEpochMilli(d.getTime()), ZoneId.systemDefault());
        }
        String s = o.toString().trim();
        if (s.isEmpty()) return null;
        try {
            return LocalDateTime.parse(s);
        } catch (Exception ignored) {}
        try {
            return LocalDateTime.ofInstant(Instant.parse(s), ZoneId.systemDefault());
        } catch (Exception ignored) {}
        try {
            return LocalDateTime.parse(s.replace(" ", "T"), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (Exception ignored) {}
        return null;
    }

    private static String safeStr(String v, String def) {
        return (v != null && !v.isBlank()) ? v.trim() : def;
    }

    private static String shortenVersion(String v) {
        if (v == null) return "Connected";
        int idx = v.indexOf(" on ");
        return idx > 0 ? v.substring(0, idx) : (v.length() > 60 ? v.substring(0, 60) + "…" : v);
    }
}
