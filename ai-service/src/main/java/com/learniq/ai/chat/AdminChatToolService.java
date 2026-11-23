package com.learniq.ai.chat;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import com.learniq.ai.rag.TenantSchemaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Admin RAG chat FunctionCallback araçlarının gerçek iş mantığı.
 *
 * KURAL: Sayısal fact'ler embedding/LLM ile DEĞİL, doğrudan tenant şemasındaki
 * tablolardan okunur (class_subject_trends, student_subject_results ...). Böylece
 * değerler her zaman doğru ve günceldir; LLM yalnızca dili düzenler.
 *
 * SQL güvenliği: her sorgunun başında switchTo() ile TenantSchemaValidator şema
 * adını doğrular; tablo adları da doğrulanmış şema adıyla NİTELİKLİ yazılır
 * (SET search_path havuz bağlantı yapısında bağlantı değişince etkisini
 * yitirebildiği için, nitelikli ad tek doğru yöntemdir).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminChatToolService {

    private final TenantSchemaService tenantSchemaService;
    private final JdbcTemplate jdbcTemplate;

    @Value("${rag.chat.at-risk-default-net-threshold:15.0}")
    private double defaultAtRiskNetThreshold;

    // ── Araç girdi kayıtları (LLM input schema'sı Jackson'dan üretilir) ──────

    /**
     * Model bazen UUID yerine sınıf/ders adını ("12-A", "Matematik") gönderir;
     * exception fırlatmak yerine null döndürerek sunucu tarafında çözümlenen UUID'nin
     * devreye girmesini sağlar.
     */
    public static class LenientUuidDeserializer extends JsonDeserializer<UUID> {
        @Override
        public UUID deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
            String text = p.getValueAsString();
            if (text == null || text.isBlank()) {
                return null;
            }
            try {
                return UUID.fromString(text.trim());
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TrendFilter(
            @JsonDeserialize(using = LenientUuidDeserializer.class) UUID classroomId,
            @JsonDeserialize(using = LenientUuidDeserializer.class) UUID examId,
            @JsonDeserialize(using = LenientUuidDeserializer.class) UUID subjectId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record AtRiskFilter(
            @JsonDeserialize(using = LenientUuidDeserializer.class) UUID classroomId,
            @JsonDeserialize(using = LenientUuidDeserializer.class) UUID examId,
            Double netThreshold) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ComparisonFilter(
            @JsonDeserialize(contentUsing = LenientUuidDeserializer.class) List<UUID> classroomIds,
            @JsonDeserialize(using = LenientUuidDeserializer.class) UUID examId) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TenantOverviewFilter() {}

    // ── Çıktı kayıtları (LLM'e JSON olarak gider) ─────────────────────────────

    public record ClassroomSubjectTrend(
            UUID classroomId,
            UUID examId,
            UUID subjectId,
            String classroomName,
            String subjectName,
            String examTitle,
            String examDate,
            BigDecimal avgNet,
            Integer questionCount,
            BigDecimal successRate,
            BigDecimal avgScore,
            int studentCount,
            BigDecimal participationRate,
            BigDecimal deltaFromPrevious,
            String trendDirection) {
        /** Geriye dönük uyumlu kurucu (soru sayısı / başarı oranı olmadan). */
        public ClassroomSubjectTrend(UUID classroomId, UUID examId, UUID subjectId,
                                     String classroomName, String subjectName, String examTitle,
                                     String examDate, BigDecimal avgNet, BigDecimal avgScore,
                                     int studentCount, BigDecimal participationRate,
                                     BigDecimal deltaFromPrevious, String trendDirection) {
            this(classroomId, examId, subjectId, classroomName, subjectName, examTitle, examDate,
                    avgNet, null, null, avgScore, studentCount, participationRate, deltaFromPrevious, trendDirection);
        }
    }

    public record AtRiskStudent(
            UUID studentId,
            String fullName,
            BigDecimal avgNet,
            BigDecimal totalScore,
            Integer classRank) {}

    public record ClassroomComparison(
            UUID classroomId,
            String classroomName,
            BigDecimal avgNet,
            Integer totalQuestionCount,
            BigDecimal overallSuccessRate,
            String bestSubject,
            String worstSubject) {
        /** Geriye dönük uyumlu kurucu. */
        public ClassroomComparison(UUID classroomId, String classroomName, BigDecimal avgNet,
                                   String bestSubject, String worstSubject) {
            this(classroomId, classroomName, avgNet, null, null, bestSubject, worstSubject);
        }
    }

    public record TenantClassroomOverview(
            UUID classroomId,
            String classroomName,
            UUID examId,
            String examTitle,
            BigDecimal avgNet,
            Integer totalQuestionCount,
            BigDecimal overallSuccessRate,
            BigDecimal participationRate,
            String bestSubject,
            BigDecimal bestSubjectNet,
            BigDecimal bestSubjectSuccessRate,
            String worstSubject,
            BigDecimal worstSubjectNet,
            BigDecimal worstSubjectSuccessRate,
            long upTrendCount,
            long downTrendCount,
            long stableTrendCount) {
        /** Geriye dönük uyumlu kurucu. */
        public TenantClassroomOverview(UUID classroomId, String classroomName, UUID examId,
                                       String examTitle, BigDecimal avgNet, BigDecimal participationRate,
                                       String bestSubject, BigDecimal bestSubjectNet,
                                       String worstSubject, BigDecimal worstSubjectNet,
                                       long upTrendCount, long downTrendCount, long stableTrendCount) {
            this(classroomId, classroomName, examId, examTitle, avgNet, null, null, participationRate,
                    bestSubject, bestSubjectNet, null, worstSubject, worstSubjectNet, null,
                    upTrendCount, downTrendCount, stableTrendCount);
        }
    }

    // ── Araç davranışları ────────────────────────────────────────────────────

    /** Sınıf-ders deneme fact'leri. examId yoksa bu sınıfın en güncel denemesi kullanılır. */
    public List<ClassroomSubjectTrend> classSubjectTrends(String tenantSchema, UUID classroomId,
                                                          UUID examId, UUID subjectId) {
        if (classroomId == null) {
            return List.of();
        }
        tenantSchemaService.switchTo(tenantSchema);
        UUID effectiveExamId = examId != null ? examId : latestExamWithTrends(tenantSchema, classroomId);
        if (effectiveExamId == null) {
            return List.of();
        }

        StringBuilder sql = new StringBuilder("""
                SELECT cst.classroom_id, cst.exam_id, cst.subject_id,
                       c.name AS classroom_name, s.name AS subject_name,
                       e.title AS exam_title, e.exam_date,
                       cst.avg_net,
                       r.question_count,
                       CASE WHEN r.question_count IS NOT NULL AND r.question_count > 0
                            THEN ROUND((cst.avg_net / r.question_count) * 100.0, 2)
                            ELSE NULL END AS success_rate,
                       cst.avg_score, cst.student_count,
                       cst.participation_rate, cst.delta_from_previous, cst.trend_direction
                FROM %1$s.class_subject_trends cst
                JOIN %1$s.classrooms c ON c.id = cst.classroom_id
                JOIN %1$s.subjects s ON s.id = cst.subject_id
                JOIN %1$s.exams e ON e.id = cst.exam_id
                LEFT JOIN %1$s.exam_type_subject_rules r
                       ON r.exam_type = e.exam_type AND r.subject_id = cst.subject_id
                WHERE cst.classroom_id = ? AND cst.exam_id = ?
                """.formatted(tenantSchema));
        List<Object> params = new ArrayList<>(List.of(classroomId, effectiveExamId));
        if (subjectId != null) {
            sql.append(" AND cst.subject_id = ?");
            params.add(subjectId);
        }
        sql.append(" ORDER BY s.name");

        return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> new ClassroomSubjectTrend(
                toUuid(rs.getObject("classroom_id")),
                toUuid(rs.getObject("exam_id")),
                toUuid(rs.getObject("subject_id")),
                rs.getString("classroom_name"),
                rs.getString("subject_name"),
                rs.getString("exam_title"),
                toDateString(rs.getObject("exam_date")),
                rs.getBigDecimal("avg_net"),
                rs.getObject("question_count") != null ? rs.getInt("question_count") : null,
                rs.getBigDecimal("success_rate"),
                rs.getBigDecimal("avg_score"),
                rs.getInt("student_count"),
                rs.getBigDecimal("participation_rate"),
                rs.getBigDecimal("delta_from_previous"),
                rs.getString("trend_direction")), params.toArray());
    }

    /** Zayıf öğrenciler (deneme ortalama net'i < eşik). examId yoksa en güncel sonuç alınır. */
    public List<AtRiskStudent> atRiskStudents(String tenantSchema, UUID classroomId,
                                              UUID examId, Double netThreshold) {
        if (classroomId == null) {
            return List.of();
        }
        tenantSchemaService.switchTo(tenantSchema);
        UUID effectiveExamId = examId != null ? examId : latestExamWithResults(tenantSchema, classroomId);
        if (effectiveExamId == null) {
            return List.of();
        }
        double threshold = netThreshold != null && netThreshold > 0 ? netThreshold : defaultAtRiskNetThreshold;

        String sql = """
                SELECT ser.student_id, u.full_name, ser.total_score, ser.class_rank,
                       AVG(ssr.net_score) AS avg_net
                FROM %1$s.student_exam_results ser
                JOIN %1$s.users u ON u.id = ser.student_id
                JOIN %1$s.student_subject_results ssr
                     ON ssr.student_id = ser.student_id AND ssr.exam_id = ser.exam_id
                WHERE ser.exam_id = ?
                  AND ser.student_id IN (SELECT student_id FROM %1$s.classroom_students WHERE classroom_id = ?)
                GROUP BY ser.student_id, u.full_name, ser.total_score, ser.class_rank
                HAVING AVG(ssr.net_score) < ?
                ORDER BY AVG(ssr.net_score) ASC, ser.class_rank ASC NULLS LAST
                """.formatted(tenantSchema);

        return jdbcTemplate.query(sql, (rs, rowNum) -> new AtRiskStudent(
                toUuid(rs.getObject("student_id")),
                rs.getString("full_name"),
                rs.getBigDecimal("avg_net"),
                rs.getBigDecimal("total_score"),
                rs.getObject("class_rank") != null ? rs.getInt("class_rank") : null),
                effectiveExamId, classroomId, threshold);
    }

    /** Sınıf sınıf karşılaştırma özeti. examId yoksa bu sınıflarda son deneme kullanılır. */
    public List<ClassroomComparison> compareClassrooms(String tenantSchema, List<UUID> classroomIds,
                                                       UUID examId) {
        tenantSchemaService.switchTo(tenantSchema);
        if (classroomIds == null || classroomIds.isEmpty()) {
            return List.of();
        }
        UUID effectiveExamId = examId != null ? examId : latestExamAmongClassrooms(tenantSchema, classroomIds);
        if (effectiveExamId == null) {
            return List.of();
        }
        String inClause = "?,".repeat(classroomIds.size());
        inClause = inClause.substring(0, inClause.length() - 1);

        String sql = """
                SELECT cst.classroom_id, c.name AS classroom_name,
                       ROUND(SUM(cst.avg_net), 2) AS avg_net,
                       SUM(r.question_count) AS total_question_count,
                       CASE WHEN SUM(r.question_count) IS NOT NULL AND SUM(r.question_count) > 0
                            THEN ROUND((SUM(cst.avg_net) / SUM(r.question_count)) * 100.0, 2)
                            ELSE NULL END AS overall_success_rate,
                       (SELECT s2.name FROM %1$s.class_subject_trends t2
                          JOIN %1$s.subjects s2 ON s2.id = t2.subject_id
                          JOIN %1$s.exams e2 ON e2.id = t2.exam_id
                          LEFT JOIN %1$s.exam_type_subject_rules r2
                                 ON r2.exam_type = e2.exam_type AND r2.subject_id = t2.subject_id
                         WHERE t2.classroom_id = cst.classroom_id AND t2.exam_id = cst.exam_id
                         ORDER BY CASE WHEN r2.question_count IS NOT NULL AND r2.question_count > 0
                                       THEN t2.avg_net / r2.question_count
                                       ELSE t2.avg_net END DESC
                         LIMIT 1) AS best_subject,
                       (SELECT s3.name FROM %1$s.class_subject_trends t3
                          JOIN %1$s.subjects s3 ON s3.id = t3.subject_id
                          JOIN %1$s.exams e3 ON e3.id = t3.exam_id
                          LEFT JOIN %1$s.exam_type_subject_rules r3
                                 ON r3.exam_type = e3.exam_type AND r3.subject_id = t3.subject_id
                         WHERE t3.classroom_id = cst.classroom_id AND t3.exam_id = cst.exam_id
                         ORDER BY CASE WHEN r3.question_count IS NOT NULL AND r3.question_count > 0
                                       THEN t3.avg_net / r3.question_count
                                       ELSE t3.avg_net END ASC
                         LIMIT 1) AS worst_subject
                FROM %1$s.class_subject_trends cst
                JOIN %1$s.classrooms c ON c.id = cst.classroom_id
                JOIN %1$s.exams e ON e.id = cst.exam_id
                LEFT JOIN %1$s.exam_type_subject_rules r
                       ON r.exam_type = e.exam_type AND r.subject_id = cst.subject_id
                WHERE cst.exam_id = ? AND cst.classroom_id IN (%2$s)
                GROUP BY cst.classroom_id, cst.exam_id, c.name
                ORDER BY SUM(cst.avg_net) DESC
                """.formatted(tenantSchema, inClause);

        List<Object> params = new ArrayList<>(List.of(effectiveExamId));
        params.addAll(classroomIds);
        return jdbcTemplate.query(sql, (rs, rowNum) -> new ClassroomComparison(
                toUuid(rs.getObject("classroom_id")),
                rs.getString("classroom_name"),
                rs.getBigDecimal("avg_net"),
                rs.getObject("total_question_count") != null ? rs.getInt("total_question_count") : null,
                rs.getBigDecimal("overall_success_rate"),
                rs.getString("best_subject"),
                rs.getString("worst_subject")), params.toArray());
    }

    /**
     * Tenant geneli dashboard özeti (Faz E): her sınıfın son denemesindeki ortalama net,
     * katılım, en güçlü/zayıf ders ve trend sayıları. İstektene bazlı değil; tüm sınıflar.
     */
    public List<TenantClassroomOverview> getTenantOverview(String tenantSchema) {
        tenantSchemaService.switchTo(tenantSchema);

        String sql = """
                WITH latest AS (
                    SELECT DISTINCT ON (t.classroom_id) t.classroom_id, t.exam_id
                    FROM %1$s.class_subject_trends t
                    JOIN %1$s.exams e ON e.id = t.exam_id
                    ORDER BY t.classroom_id, e.exam_date DESC, t.exam_id DESC
                ),
                scored AS (
                    SELECT t.classroom_id, t.exam_id, s.name AS subject_name, t.avg_net,
                           CASE WHEN r.question_count IS NOT NULL AND r.question_count > 0
                                THEN ROUND((t.avg_net / r.question_count) * 100.0, 2)
                                ELSE NULL END AS success_rate,
                           CASE WHEN r.question_count IS NOT NULL AND r.question_count > 0
                                THEN t.avg_net / r.question_count
                                ELSE t.avg_net END AS rank_metric
                    FROM %1$s.class_subject_trends t
                    JOIN %1$s.subjects s ON s.id = t.subject_id
                    JOIN %1$s.exams e ON e.id = t.exam_id
                    LEFT JOIN %1$s.exam_type_subject_rules r
                           ON r.exam_type = e.exam_type AND r.subject_id = t.subject_id
                )
                SELECT l.classroom_id, c.name AS classroom_name, l.exam_id, e.title AS exam_title,
                       ROUND(SUM(t.avg_net), 2) AS avg_net,
                       SUM(r.question_count) AS total_question_count,
                       CASE WHEN SUM(r.question_count) IS NOT NULL AND SUM(r.question_count) > 0
                            THEN ROUND((SUM(t.avg_net) / SUM(r.question_count)) * 100.0, 2)
                            ELSE NULL END AS overall_success_rate,
                       ROUND(AVG(t.participation_rate), 2) AS participation_rate,
                       (SELECT sc.subject_name FROM scored sc
                         WHERE sc.classroom_id = l.classroom_id AND sc.exam_id = l.exam_id
                         ORDER BY sc.rank_metric DESC LIMIT 1) AS best_subject,
                       (SELECT sc.avg_net FROM scored sc
                         WHERE sc.classroom_id = l.classroom_id AND sc.exam_id = l.exam_id
                         ORDER BY sc.rank_metric DESC LIMIT 1) AS best_subject_net,
                       (SELECT sc.success_rate FROM scored sc
                         WHERE sc.classroom_id = l.classroom_id AND sc.exam_id = l.exam_id
                         ORDER BY sc.rank_metric DESC LIMIT 1) AS best_subject_success_rate,
                       (SELECT sc.subject_name FROM scored sc
                         WHERE sc.classroom_id = l.classroom_id AND sc.exam_id = l.exam_id
                         ORDER BY sc.rank_metric ASC LIMIT 1) AS worst_subject,
                       (SELECT sc.avg_net FROM scored sc
                         WHERE sc.classroom_id = l.classroom_id AND sc.exam_id = l.exam_id
                         ORDER BY sc.rank_metric ASC LIMIT 1) AS worst_subject_net,
                       (SELECT sc.success_rate FROM scored sc
                         WHERE sc.classroom_id = l.classroom_id AND sc.exam_id = l.exam_id
                         ORDER BY sc.rank_metric ASC LIMIT 1) AS worst_subject_success_rate,
                       COUNT(*) FILTER (WHERE t.trend_direction = 'UP') AS up_count,
                       COUNT(*) FILTER (WHERE t.trend_direction = 'DOWN') AS down_count,
                       COUNT(*) FILTER (WHERE t.trend_direction = 'STABLE') AS stable_count
                FROM latest l
                JOIN %1$s.classrooms c ON c.id = l.classroom_id
                JOIN %1$s.exams e ON e.id = l.exam_id
                JOIN %1$s.class_subject_trends t ON t.classroom_id = l.classroom_id AND t.exam_id = l.exam_id
                LEFT JOIN %1$s.exam_type_subject_rules r
                       ON r.exam_type = e.exam_type AND r.subject_id = t.subject_id
                GROUP BY l.classroom_id, c.name, l.exam_id, e.title, e.exam_date
                ORDER BY c.name
                """.formatted(tenantSchema);

        return jdbcTemplate.query(sql, (rs, rowNum) -> new TenantClassroomOverview(
                toUuid(rs.getObject("classroom_id")),
                rs.getString("classroom_name"),
                toUuid(rs.getObject("exam_id")),
                rs.getString("exam_title"),
                rs.getBigDecimal("avg_net"),
                rs.getObject("total_question_count") != null ? rs.getInt("total_question_count") : null,
                rs.getBigDecimal("overall_success_rate"),
                rs.getBigDecimal("participation_rate"),
                rs.getString("best_subject"),
                rs.getBigDecimal("best_subject_net"),
                rs.getBigDecimal("best_subject_success_rate"),
                rs.getString("worst_subject"),
                rs.getBigDecimal("worst_subject_net"),
                rs.getBigDecimal("worst_subject_success_rate"),
                rs.getLong("up_count"),
                rs.getLong("down_count"),
                rs.getLong("stable_count")));
    }

    // ── Varsayılan deneme seçimi ─────────────────────────────────────────────

    private UUID latestExamWithTrends(String tenantSchema, UUID classroomId) {
        try {
            return jdbcTemplate.queryForObject("""
                    SELECT cst.exam_id
                    FROM %1$s.class_subject_trends cst
                    JOIN %1$s.exams e ON e.id = cst.exam_id
                    WHERE cst.classroom_id = ?
                    ORDER BY e.exam_date DESC, cst.calculated_at DESC
                    LIMIT 1
                    """.formatted(tenantSchema),
                    UUID.class, classroomId);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    private UUID latestExamWithResults(String tenantSchema, UUID classroomId) {
        try {
            return jdbcTemplate.queryForObject("""
                    SELECT ser.exam_id
                    FROM %1$s.student_exam_results ser
                    JOIN %1$s.exams e ON e.id = ser.exam_id
                    WHERE ser.student_id IN
                          (SELECT student_id FROM %1$s.classroom_students WHERE classroom_id = ?)
                    ORDER BY e.exam_date DESC
                    LIMIT 1
                    """.formatted(tenantSchema),
                    UUID.class, classroomId);
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    private UUID latestExamAmongClassrooms(String tenantSchema, List<UUID> classroomIds) {
        String inClause = "?,".repeat(classroomIds.size());
        inClause = inClause.substring(0, inClause.length() - 1);
        try {
            return jdbcTemplate.queryForObject("""
                    SELECT cst.exam_id
                    FROM %1$s.class_subject_trends cst
                    JOIN %1$s.exams e ON e.id = cst.exam_id
                    WHERE cst.classroom_id IN (%2$s)
                    ORDER BY e.exam_date DESC
                    LIMIT 1
                    """.formatted(tenantSchema, inClause),
                    UUID.class, classroomIds.toArray());
        } catch (EmptyResultDataAccessException e) {
            return null;
        }
    }

    // ── Yardımcılar ──────────────────────────────────────────────────────────

    private UUID toUuid(Object value) {
        if (value == null) return null;
        return value instanceof UUID u ? u : UUID.fromString(value.toString());
    }

    private String toDateString(Object value) {
        return value == null ? null : value.toString();
    }
}
