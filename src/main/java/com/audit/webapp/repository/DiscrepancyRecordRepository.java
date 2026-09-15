package com.audit.webapp.repository;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.DiscrepancyRecord.DiscrepancyStatus;
import com.audit.webapp.entity.DiscrepancyRecord.DiscrepancyType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Repository
public interface DiscrepancyRecordRepository extends JpaRepository<DiscrepancyRecord, Long>, 
        JpaSpecificationExecutor<DiscrepancyRecord> {

    // Legacy unbounded — kept for small backward-compat callers but prefer paged variants below
    List<DiscrepancyRecord> findByIngestionBatchId(Long batchId);

    Page<DiscrepancyRecord> findByIngestionBatchId(Long batchId, Pageable pageable);

    Page<DiscrepancyRecord> findByIngestionBatchIdAndTsp(Long batchId, String tsp, Pageable pageable);

    Page<DiscrepancyRecord> findByIngestionBatchIdAndDiscrepancyType(Long batchId, DiscrepancyType type, Pageable pageable);

    List<DiscrepancyRecord> findByDiscrepancyType(DiscrepancyType type);

    List<DiscrepancyRecord> findByAlertId(String alertId);

    List<DiscrepancyRecord> findByTsp(String tsp);

    List<DiscrepancyRecord> findByState(String state);

    List<DiscrepancyRecord> findByStatus(DiscrepancyStatus status);

    @Query("SELECT COUNT(DISTINCT d.alertId) FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId")
    Long countDistinctAlertsByBatchId(@Param("batchId") Long batchId);

    @Query("SELECT d.tsp, COUNT(d) FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId GROUP BY d.tsp")
    List<Object[]> countByTspForBatch(@Param("batchId") Long batchId);

    @Query("SELECT d.discrepancyType, COUNT(d) FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId GROUP BY d.discrepancyType")
    List<Object[]> countByTypeForBatch(@Param("batchId") Long batchId);

    @Query("SELECT CAST(d.detectionTime AS date), COUNT(d) FROM DiscrepancyRecord d WHERE d.detectionTime >= :startDate GROUP BY CAST(d.detectionTime AS date) ORDER BY CAST(d.detectionTime AS date)")
    List<Object[]> countByDateSince(@Param("startDate") LocalDateTime startDate);

    long countByIngestionBatchId(Long batchId);

    @Query("SELECT COUNT(d) FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND d.tsp = :tsp AND d.discrepancyType = :type")
    long countByBatchAndTspAndType(@Param("batchId") Long batchId, @Param("tsp") String tsp, @Param("type") DiscrepancyType type);

    // Efficient min/max without loading all rows
    @Query("SELECT MIN(d.detectionTime) FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId")
    LocalDateTime findMinDetectionTimeByBatchId(@Param("batchId") Long batchId);

    @Query("SELECT MAX(d.detectionTime) FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId")
    LocalDateTime findMaxDetectionTimeByBatchId(@Param("batchId") Long batchId);

    // Filtered paged query with detectionTime range — for scalable export/report without Java filtering
    @Query("SELECT d FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND LOWER(d.tsp) = LOWER(:tsp) AND d.detectionTime BETWEEN :start AND :end")
    Page<DiscrepancyRecord> findByBatchAndTspAndDetectionTimeBetween(
            @Param("batchId") Long batchId,
            @Param("tsp") String tsp,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end,
            Pageable pageable);

    @Query("SELECT d FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND d.detectionTime BETWEEN :start AND :end")
    Page<DiscrepancyRecord> findByBatchAndDetectionTimeBetween(
            @Param("batchId") Long batchId,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end,
            Pageable pageable);

    // For streaming export — ordered slice by id to avoid offset performance degradation on huge tables
    @Query("SELECT d FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND d.id > :lastId ORDER BY d.id ASC")
    List<DiscrepancyRecord> findNextChunkByBatchId(@Param("batchId") Long batchId, @Param("lastId") Long lastId, Pageable pageable);

    @Query("SELECT d FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND d.id > :lastId AND LOWER(d.tsp) = LOWER(:tsp) ORDER BY d.id ASC")
    List<DiscrepancyRecord> findNextChunkByBatchAndTsp(@Param("batchId") Long batchId, @Param("tsp") String tsp, @Param("lastId") Long lastId, Pageable pageable);

    @Query("SELECT d FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND d.id > :lastId AND LOWER(d.tsp) = LOWER(:tsp) AND d.detectionTime BETWEEN :start AND :end ORDER BY d.id ASC")
    List<DiscrepancyRecord> findNextChunkByBatchTspTime(@Param("batchId") Long batchId, @Param("tsp") String tsp, @Param("lastId") Long lastId, @Param("start") LocalDateTime start, @Param("end") LocalDateTime end, Pageable pageable);

    @Query("SELECT d FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND d.id > :lastId AND LOWER(d.tsp) = LOWER(:tsp) AND d.discrepancyType = :type AND d.detectionTime BETWEEN :start AND :end ORDER BY d.id ASC")
    List<DiscrepancyRecord> findNextChunkByBatchTspTypeTime(@Param("batchId") Long batchId, @Param("tsp") String tsp, @Param("lastId") Long lastId, @Param("type") DiscrepancyType type, @Param("start") LocalDateTime start, @Param("end") LocalDateTime end, Pageable pageable);

    @Query("SELECT d FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND d.id > :lastId AND LOWER(d.tsp) = LOWER(:tsp) AND d.discrepancyType IN :types AND d.detectionTime BETWEEN :start AND :end ORDER BY d.id ASC")
    List<DiscrepancyRecord> findNextChunkByBatchTspTypesTime(@Param("batchId") Long batchId, @Param("tsp") String tsp, @Param("lastId") Long lastId, @Param("types") List<DiscrepancyType> types, @Param("start") LocalDateTime start, @Param("end") LocalDateTime end, Pageable pageable);

    // Top alerts aggregation done in DB — avoid loading all records to compute in Java
    @Query("SELECT d.alertId, COUNT(d) as cnt FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId GROUP BY d.alertId ORDER BY COUNT(d) DESC")
    List<Object[]> findTopAlertsByBatchId(@Param("batchId") Long batchId, Pageable pageable);

    // Lightweight count for max detection-delay stats without loading entities
    @Query("SELECT MAX(d.feedbackDelaySeconds) FROM DiscrepancyRecord d WHERE d.ingestionBatchId = :batchId AND d.discrepancyType = :type")
    Long findMaxFeedbackDelayByBatchAndType(@Param("batchId") Long batchId, @Param("type") DiscrepancyType type);
}
