package com.audit.webapp.service;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.entity.DiscrepancyRecord.DiscrepancyStatus;
import com.audit.webapp.entity.DiscrepancyRecord.DiscrepancyType;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import jakarta.persistence.criteria.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Service for searching and filtering discrepancy records (Problem Statement Section 6)
 * Supports both paginated (scalable) and legacy list queries.
 */
@Service
@RequiredArgsConstructor
public class DiscrepancySearchService {

    private final DiscrepancyRecordRepository repository;

    private static final int MAX_PAGE_SIZE = 200;
    private static final int DEFAULT_PAGE_SIZE = 50;

    public DiscrepancyRecord findById(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new RuntimeException("Discrepancy record not found: " + id));
    }

    public List<DiscrepancyRecord> findByAlertId(String alertId) {
        return repository.findByAlertId(alertId);
    }

    public List<DiscrepancyRecord> findByTypeAndBatch(DiscrepancyType type, Long batchId) {
        Specification<DiscrepancyRecord> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("discrepancyType"), type));
            if (batchId != null) {
                predicates.add(cb.equal(root.get("ingestionBatchId"), batchId));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        return repository.findAll(spec);
    }

    public Page<DiscrepancyRecord> findByTypeAndBatchPaged(DiscrepancyType type, Long batchId, Pageable pageable) {
        pageable = sanitizePageable(pageable);
        Specification<DiscrepancyRecord> spec = (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(cb.equal(root.get("discrepancyType"), type));
            if (batchId != null) {
                predicates.add(cb.equal(root.get("ingestionBatchId"), batchId));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        return repository.findAll(spec, pageable);
    }

    public List<DiscrepancyRecord> search(DiscrepancySearchCriteria criteria) {
        Specification<DiscrepancyRecord> spec = buildSpecification(criteria);
        return repository.findAll(spec);
    }

    public Page<DiscrepancyRecord> search(DiscrepancySearchCriteria criteria, Pageable pageable) {
        pageable = sanitizePageable(pageable);
        Specification<DiscrepancyRecord> spec = buildSpecification(criteria);
        return repository.findAll(spec, pageable);
    }

    public long count(DiscrepancySearchCriteria criteria) {
        Specification<DiscrepancyRecord> spec = buildSpecification(criteria);
        return repository.count(spec);
    }

    public Pageable sanitizePageable(Pageable pageable) {
        if (pageable == null) {
            return PageRequest.of(0, DEFAULT_PAGE_SIZE, Sort.by(Sort.Direction.DESC, "id"));
        }
        int size = pageable.getPageSize();
        if (size > MAX_PAGE_SIZE) size = MAX_PAGE_SIZE;
        if (size <= 0) size = DEFAULT_PAGE_SIZE;
        int page = pageable.getPageNumber();
        if (page < 0) page = 0;
        if (page > 1000) page = 1000; // deep offset guard — use keyset export for beyond
        Sort sort = pageable.getSort().isSorted() ? pageable.getSort() : Sort.by(Sort.Direction.DESC, "id");
        return PageRequest.of(page, size, sort);
    }

    private Specification<DiscrepancyRecord> buildSpecification(DiscrepancySearchCriteria criteria) {
        return (root, query, cb) -> {
            List<Predicate> predicates = new ArrayList<>();

            if (criteria.getAlertId() != null && !criteria.getAlertId().trim().isEmpty()) {
                predicates.add(cb.like(cb.lower(root.get("alertId")), 
                        "%" + criteria.getAlertId().toLowerCase() + "%"));
            }

            if (criteria.getStartDate() != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("detectionTime"), criteria.getStartDate()));
            }

            if (criteria.getEndDate() != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("detectionTime"), criteria.getEndDate()));
            }

            if (criteria.getTsp() != null && !criteria.getTsp().trim().isEmpty()) {
                predicates.add(cb.equal(root.get("tsp"), criteria.getTsp()));
            }

            if (criteria.getDiscrepancyType() != null) {
                predicates.add(cb.equal(root.get("discrepancyType"), criteria.getDiscrepancyType()));
            }

            if (criteria.getState() != null && !criteria.getState().trim().isEmpty()) {
                predicates.add(cb.like(cb.lower(root.get("state")), 
                        "%" + criteria.getState().toLowerCase() + "%"));
            }

            if (criteria.getDistrict() != null && !criteria.getDistrict().trim().isEmpty()) {
                predicates.add(cb.like(cb.lower(root.get("district")), 
                        "%" + criteria.getDistrict().toLowerCase() + "%"));
            }

            if (criteria.getAlertAuthorizingAgency() != null && !criteria.getAlertAuthorizingAgency().trim().isEmpty()) {
                predicates.add(cb.like(cb.lower(root.get("alertAuthorizingAgency")),
                        "%" + criteria.getAlertAuthorizingAgency().toLowerCase() + "%"));
            }

            if (criteria.getSeverity() != null && !criteria.getSeverity().trim().isEmpty()) {
                predicates.add(cb.equal(cb.lower(root.get("severity")), criteria.getSeverity().toLowerCase()));
            }

            if (criteria.getPriority() != null && !criteria.getPriority().trim().isEmpty()) {
                predicates.add(cb.equal(cb.lower(root.get("priority")), criteria.getPriority().toLowerCase()));
            }

            if (criteria.getDisseminationStatus() != null && !criteria.getDisseminationStatus().trim().isEmpty()) {
                predicates.add(cb.like(cb.lower(root.get("event")),
                        "%" + criteria.getDisseminationStatus().toLowerCase() + "%"));
            }

            if (criteria.getFeedbackStatus() != null && !criteria.getFeedbackStatus().trim().isEmpty()) {
                predicates.add(cb.like(cb.lower(root.get("relevantParameters")),
                        "%" + criteria.getFeedbackStatus().toLowerCase() + "%"));
            }

            if (criteria.getStatus() != null) {
                predicates.add(cb.equal(root.get("status"), criteria.getStatus()));
            }

            if (criteria.getMinCellCount() != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("cellCount"), criteria.getMinCellCount()));
            }

            if (criteria.getMaxCellCount() != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("cellCount"), criteria.getMaxCellCount()));
            }

            if (criteria.getMinSubscriberCount() != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("subscriberCount"), criteria.getMinSubscriberCount()));
            }

            if (criteria.getMaxSubscriberCount() != null) {
                predicates.add(cb.lessThanOrEqualTo(root.get("subscriberCount"), criteria.getMaxSubscriberCount()));
            }

            if (criteria.getBatchId() != null) {
                predicates.add(cb.equal(root.get("ingestionBatchId"), criteria.getBatchId()));
            }

            return cb.and(predicates.toArray(new Predicate[0]));
        };
    }

    /**
     * Criteria object for combined filtering (Problem Statement Section 6)
     */
    public static class DiscrepancySearchCriteria {
        private String alertId;
        private LocalDateTime startDate;
        private LocalDateTime endDate;
        private String tsp;
        private DiscrepancyType discrepancyType;
        private String state;
        private String district;
        private String alertAuthorizingAgency;
        private String severity;
        private String priority;
        private String disseminationStatus;
        private String feedbackStatus;
        private DiscrepancyStatus status;
        private Long minCellCount;
        private Long maxCellCount;
        private Long minSubscriberCount;
        private Long maxSubscriberCount;
        private Long batchId;

        // Getters and setters
        public String getAlertId() { return alertId; }
        public void setAlertId(String alertId) { this.alertId = alertId; }

        public LocalDateTime getStartDate() { return startDate; }
        public void setStartDate(LocalDateTime startDate) { this.startDate = startDate; }

        public LocalDateTime getEndDate() { return endDate; }
        public void setEndDate(LocalDateTime endDate) { this.endDate = endDate; }

        public String getTsp() { return tsp; }
        public void setTsp(String tsp) { this.tsp = tsp; }

        public DiscrepancyType getDiscrepancyType() { return discrepancyType; }
        public void setDiscrepancyType(DiscrepancyType discrepancyType) { this.discrepancyType = discrepancyType; }

        public String getState() { return state; }
        public void setState(String state) { this.state = state; }

        public String getDistrict() { return district; }
        public void setDistrict(String district) { this.district = district; }

        public String getAlertAuthorizingAgency() { return alertAuthorizingAgency; }
        public void setAlertAuthorizingAgency(String alertAuthorizingAgency) { 
            this.alertAuthorizingAgency = alertAuthorizingAgency; 
        }

        public String getSeverity() { return severity; }
        public void setSeverity(String severity) { this.severity = severity; }

        public String getPriority() { return priority; }
        public void setPriority(String priority) { this.priority = priority; }

        public String getDisseminationStatus() { return disseminationStatus; }
        public void setDisseminationStatus(String s) { this.disseminationStatus = s; }
        public String getFeedbackStatus() { return feedbackStatus; }
        public void setFeedbackStatus(String s) { this.feedbackStatus = s; }

        public DiscrepancyStatus getStatus() { return status; }
        public void setStatus(DiscrepancyStatus status) { this.status = status; }

        public Long getMinCellCount() { return minCellCount; }
        public void setMinCellCount(Long minCellCount) { this.minCellCount = minCellCount; }

        public Long getMaxCellCount() { return maxCellCount; }
        public void setMaxCellCount(Long maxCellCount) { this.maxCellCount = maxCellCount; }

        public Long getMinSubscriberCount() { return minSubscriberCount; }
        public void setMinSubscriberCount(Long minSubscriberCount) { this.minSubscriberCount = minSubscriberCount; }

        public Long getMaxSubscriberCount() { return maxSubscriberCount; }
        public void setMaxSubscriberCount(Long maxSubscriberCount) { this.maxSubscriberCount = maxSubscriberCount; }

        public Long getBatchId() { return batchId; }
        public void setBatchId(Long batchId) { this.batchId = batchId; }
    }
}
