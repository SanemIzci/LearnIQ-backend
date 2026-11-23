package com.learniq.ai.rag;

import com.learniq.common.tenant.TenantSchemaValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Embedding model geçişi ve ilk veri yükleme için batch re-embedding / sync.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RagBackfillService {

    private final TenantSchemaService tenantSchemaService;
    private final RagDocumentRepository ragDocumentRepository;
    private final EmbeddingModel embeddingModel;
    private final IngestionService ingestionService;
    private final JdbcTemplate jdbcTemplate;
    private final RagMetrics ragMetrics;

    @Value("${rag.embedding.model-sig:gemini-embedding-001@768}")
    private String embeddingModelSig;

    @Value("${rag.embedding.dimensions:768}")
    private Integer embeddingDims;

    public record BackfillResult(int candidates, int updated, int failed) {}

    public BackfillResult backfill(String tenantSchema, int batchSize) {
        tenantSchemaService.switchTo(tenantSchema);
        ragDocumentRepository.ensureEmbeddingColumn(tenantSchema, embeddingDims);

        // 1. Sınav analizlerini ve öğretmen gözlemlerini tara, eksik olanları fact doc olarak oluştur
        syncFromTenantTables(tenantSchema);

        int effectiveBatch = batchSize > 0 ? batchSize : 50;

        List<RagDocumentRepository.BackfillCandidate> candidates =
                ragDocumentRepository.findBackfillCandidates(tenantSchema, embeddingModelSig, effectiveBatch);

        int updated = 0;
        int failed = 0;
        for (RagDocumentRepository.BackfillCandidate candidate : candidates) {
            try {
                List<Double> embedding = embeddingModel.embed(candidate.content());
                ragDocumentRepository.updateEmbedding(tenantSchema, candidate.sourceType(),
                        candidate.sourceId(), embedding, embeddingModelSig, embeddingDims);
                ragMetrics.embedded();
                updated++;
            } catch (RuntimeException e) {
                failed++;
                log.warn("Backfill başarısız: source={}/{} → {}",
                        candidate.sourceType(), candidate.sourceId(), e.getMessage());
            }
        }
        log.info("Backfill tamamlandı: schema={} model={} aday={} updated={} failed={}",
                tenantSchema, embeddingModelSig, candidates.size(), updated, failed);
        return new BackfillResult(candidates.size(), updated, failed);
    }

    public void syncFromTenantTables(String tenantSchema) {
        String validated = TenantSchemaValidator.requireValid(tenantSchema);
        // 1. class_subject_trends'deki tüm sınıf x sınav çiftlerini fact doc olarak ingest et
        try {
            List<Map<String, Object>> pairs = jdbcTemplate.queryForList("""
                    SELECT DISTINCT exam_id, classroom_id
                    FROM %s.class_subject_trends
                    """.formatted(validated));
            for (Map<String, Object> pair : pairs) {
                UUID examId = (UUID) pair.get("exam_id");
                UUID classroomId = (UUID) pair.get("classroom_id");
                if (examId != null && classroomId != null) {
                    ingestionService.ingestClassAnalysis(tenantSchema, examId, classroomId);
                }
            }
        } catch (Exception e) {
            log.warn("class_subject_trends senkronizasyonu atlandı: {}", e.getMessage());
        }

        // 2. teacher_observations'daki tüm gözlemleri ingest et
        try {
            List<UUID> obsIds = jdbcTemplate.queryForList("""
                    SELECT id FROM %s.teacher_observations
                    """.formatted(validated), UUID.class);
            for (UUID obsId : obsIds) {
                if (obsId != null) {
                    ingestionService.ingestObservation(tenantSchema, obsId);
                }
            }
        } catch (Exception e) {
            log.warn("teacher_observations senkronizasyonu atlandı: {}", e.getMessage());
        }
    }
}
