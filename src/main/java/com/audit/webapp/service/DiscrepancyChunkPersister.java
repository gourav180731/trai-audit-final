package com.audit.webapp.service;

import com.audit.webapp.entity.DiscrepancyRecord;
import com.audit.webapp.repository.DiscrepancyRecordRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Isolated Spring bean so that REQUIRES_NEW is honoured via proxy.
 * Do NOT call persistChunk via self-invocation — inject this bean instead.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DiscrepancyChunkPersister {

    private final DiscrepancyRecordRepository discrepancyRepository;

    @PersistenceContext
    private EntityManager entityManager;

    @Value("${app.processing.batch-size:1000}")
    private int batchSize;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void persistChunk(List<DiscrepancyRecord> chunk) {
        if (chunk == null || chunk.isEmpty()) return;
        log.info("Persisting chunk of {} discrepancy records (batchSize={})", chunk.size(), batchSize);
        for (int i = 0; i < chunk.size(); i += batchSize) {
            int end = Math.min(i + batchSize, chunk.size());
            List<DiscrepancyRecord> sub = chunk.subList(i, end);
            discrepancyRepository.saveAll(sub);
            discrepancyRepository.flush();
            // clear persistence context to bound memory — safe because sub is detached after flush
            entityManager.clear();
            if ((i / batchSize) % 20 == 0) {
                log.debug("Flushed sub-chunk {}/{} ({} records)", (i / batchSize) + 1, (chunk.size() + batchSize - 1) / batchSize, sub.size());
            }
        }
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void persistAllInChunks(List<DiscrepancyRecord> records) {
        persistChunk(records);
    }
}
