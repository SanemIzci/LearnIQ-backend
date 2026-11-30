package com.learniq.ai.chat;

import com.learniq.ai.rag.TenantSchemaService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.AssertionsForInterfaceTypes.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("AdminChatToolService Unit Tests")
class AdminChatToolServiceTest {

    private static final String TENANT = "akademi_1";

    @Mock
    private TenantSchemaService tenantSchemaService;

    @Mock
    private JdbcTemplate jdbcTemplate;

    private AdminChatToolService toolService;

    private final UUID classroomId = UUID.randomUUID();
    private final UUID examId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        toolService = new AdminChatToolService(tenantSchemaService, jdbcTemplate);
        ReflectionTestUtils.setField(toolService, "defaultAtRiskNetThreshold", 60.0);
        ReflectionTestUtils.setField(toolService, "defaultAtRiskSuccessRateThreshold", 50.0);
    }

    private void stubLatestExam(UUID id) {
        when(jdbcTemplate.queryForObject(contains(TENANT + ".class_subject_trends"), eq(UUID.class),
                eq(classroomId))).thenReturn(id);
    }

    @Test
    @DisplayName("classSubjectTrends - examId verilmezse son deneme seçilir, şema nitelikli SQL koşar")
    void classSubjectTrends_defaultsToLatestExam() {
        stubLatestExam(examId);
        when(jdbcTemplate.query(contains("FROM " + TENANT + ".class_subject_trends"), any(RowMapper.class),
                eq(classroomId), eq(examId))).thenReturn(List.of(
                new AdminChatToolService.ClassroomSubjectTrend(classroomId, examId, UUID.randomUUID(),
                        "12-A", "Matematik", "TYT Deneme 3", "2026-10-20",
                        BigDecimal.valueOf(24.6), null, 28,
                        BigDecimal.valueOf(93.33), BigDecimal.valueOf(1.4), "UP")));

        List<AdminChatToolService.ClassroomSubjectTrend> rows =
                toolService.classSubjectTrends(TENANT, classroomId, null, null);

        verify(tenantSchemaService).switchTo(TENANT);
        verify(jdbcTemplate).queryForObject(anyString(), eq(UUID.class), eq(classroomId));
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).avgNet()).isEqualByComparingTo("24.6");
    }

    @Test
    @DisplayName("classSubjectTrends - sınıfın hiç trend satırı yoksa boş döner (ikinci sorguya geçilmez)")
    void classSubjectTrends_noExam_returnsEmpty() {
        when(jdbcTemplate.queryForObject(anyString(), eq(UUID.class), eq(classroomId)))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        List<AdminChatToolService.ClassroomSubjectTrend> rows =
                toolService.classSubjectTrends(TENANT, classroomId, null, null);

        assertThat(rows).isEmpty();
        verify(jdbcTemplate, never()).query(anyString(), any(RowMapper.class), any(), any());
    }

    @Test
    @DisplayName("classSubjectTrends - subjectId filtresi eşik kolonu ekler")
    void classSubjectTrends_subjectPreFilter() {
        when(jdbcTemplate.query(contains("cst.subject_id = ?"), any(RowMapper.class),
                eq(classroomId), eq(examId), any(UUID.class))).thenReturn(List.of());

        toolService.classSubjectTrends(TENANT, classroomId, examId, UUID.randomUUID());

        verify(jdbcTemplate).query(contains("cst.subject_id = ?"), any(RowMapper.class),
                eq(classroomId), eq(examId), any(UUID.class));
    }

    @Test
    @DisplayName("atRiskStudents - açık toplam net eşiği verildiğinde SUM(ssr.net_score) < eşik kullanılır")
    void atRiskStudents_withThreshold() {
        when(jdbcTemplate.query(contains("HAVING SUM(ssr.net_score) < ?"), any(RowMapper.class),
                eq(classroomId), eq(examId), eq(55.0))).thenReturn(List.of(
                new AdminChatToolService.AtRiskStudent(UUID.randomUUID(), "Ali Veli", "12-B", "2026 TYT Deneme 2",
                        BigDecimal.valueOf(50.75), 120, BigDecimal.valueOf(42.29), BigDecimal.valueOf(50.75), 9)));

        List<AdminChatToolService.AtRiskStudent> rows =
                toolService.atRiskStudents(TENANT, classroomId, examId, 55.0);

        verify(tenantSchemaService).switchTo(TENANT);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).fullName()).isEqualTo("Ali Veli");
        assertThat(rows.get(0).successRate()).isEqualByComparingTo("42.29");
    }

    @Test
    @DisplayName("atRiskStudents - null eşik → varsayılan başarı oranı (%50.0) ve yedek toplam net (60.0) kullanılır")
    void atRiskStudents_nullThreshold_usesDefault() {
        when(jdbcTemplate.query(contains("SUM(r.question_count)"), any(RowMapper.class),
                eq(classroomId), eq(examId), eq(50.0), eq(60.0))).thenReturn(List.of());

        toolService.atRiskStudents(TENANT, classroomId, examId, null);

        verify(jdbcTemplate).query(contains("SUM(r.question_count)"), any(RowMapper.class),
                eq(classroomId), eq(examId), eq(50.0), eq(60.0));
    }

    @Test
    @DisplayName("teacherObservations - sınıf ve branş anahtar kelimesi ile gözlemleri döndürür")
    void teacherObservations_filtersByClassroomAndKeyword() {
        UUID subjectId = UUID.randomUUID();
        when(jdbcTemplate.query(contains("FROM " + TENANT + ".teacher_observations"), any(RowMapper.class),
                eq(classroomId), eq(subjectId), eq("%Fizik%"), eq("%Fizik%")))
                .thenReturn(List.of(new AdminChatToolService.TeacherObservationItem(
                        "12-A", "TYT Fizik", "2026 TYT Deneme 2", "2026-11-20",
                        "Optik ve Elektrik Devreleri konularında eksiklik var.")));

        List<AdminChatToolService.TeacherObservationItem> items =
                toolService.teacherObservations(TENANT, classroomId, subjectId, "TYT Fizik");

        verify(tenantSchemaService).switchTo(TENANT);
        assertThat(items).hasSize(1);
        assertThat(items.get(0).content()).contains("Optik");
    }

    @Test
    @DisplayName("LenientUuidListDeserializer & LenientDoubleDeserializer - geçersiz/metin LLM girdilerinde çökmez")
    void lenientDeserializers_handleMalformedLlmJson() throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        AdminChatToolService.ComparisonFilter cmp = mapper.readValue(
                "{\"classroomIds\":\"12-A, 12-B\",\"examId\":\"son\"}",
                AdminChatToolService.ComparisonFilter.class);
        assertThat(cmp.classroomIds()).isEmpty();
        assertThat(cmp.examId()).isNull();

        AdminChatToolService.AtRiskFilter risk = mapper.readValue(
                "{\"classroomId\":\"12-B\",\"netThreshold\":\"\",\"successRateThreshold\":\"%50\",\"classroomName\":\"12-B\"}",
                AdminChatToolService.AtRiskFilter.class);
        assertThat(risk.classroomId()).isNull();
        assertThat(risk.netThreshold()).isNull();
        assertThat(risk.successRateThreshold()).isEqualTo(50.0);
        assertThat(risk.classroomName()).isEqualTo("12-B");
    }

    @Test
    @DisplayName("atRiskStudents - deneme yoksa boş döner")
    void atRiskStudents_noExam_returnsEmpty() {
        when(jdbcTemplate.queryForObject(anyString(), eq(UUID.class), eq(classroomId)))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        List<AdminChatToolService.AtRiskStudent> rows =
                toolService.atRiskStudents(TENANT, classroomId, null, null);

        assertThat(rows).isEmpty();
        verify(jdbcTemplate, never()).query(anyString(), any(RowMapper.class), any(), any(), any());
    }

    @Test
    @DisplayName("compareClassrooms - boş liste hiçbir sorguya geçmez")
    void compareClassrooms_emptyList_returnsEmpty() {
        List<AdminChatToolService.ClassroomComparison> rows =
                toolService.compareClassrooms(TENANT, List.of(), null);

        assertThat(rows).isEmpty();
        verify(tenantSchemaService).switchTo(TENANT);
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    @DisplayName("compareClassrooms - IN (?,?) cümlesi + exam parametresi doğru kurulur")
    void compareClassrooms_inClause() {
        UUID classroom2 = UUID.randomUUID();
        when(jdbcTemplate.queryForObject(contains(TENANT + ".class_subject_trends"), eq(UUID.class),
                eq(classroomId), eq(classroom2)))
                .thenThrow(new org.springframework.dao.EmptyResultDataAccessException(1));

        List<AdminChatToolService.ClassroomComparison> rows =
                toolService.compareClassrooms(TENANT, List.of(classroomId, classroom2), null);

        assertThat(rows).isEmpty();
        verify(jdbcTemplate).queryForObject(anyString(), eq(UUID.class), eq(classroomId), eq(classroom2));
    }

    @Test
    @DisplayName("getTenantOverview - şema nitelikli dashboard SQL'i koşar, switchTo çağrılır")
    void tenantOverview_schemaQualifiedQuery() {
        when(jdbcTemplate.query(contains(".class_subject_trends t"), any(RowMapper.class)))
                .thenReturn(List.of(new AdminChatToolService.TenantClassroomOverview(
                        classroomId, "9A", examId, "TYT Deneme 3",
                        BigDecimal.valueOf(21.4), BigDecimal.valueOf(90.0),
                        "Geometri", BigDecimal.valueOf(24.0),
                        "Sözel Mantık", BigDecimal.valueOf(18.2),
                        4, 2, 5)));

        List<AdminChatToolService.TenantClassroomOverview> rows = toolService.getTenantOverview(TENANT);

        verify(tenantSchemaService).switchTo(TENANT);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).classroomName()).isEqualTo("9A");
        assertThat(rows.get(0).avgNet()).isEqualByComparingTo("21.4");
        assertThat(rows.get(0).upTrendCount()).isEqualTo(4);
        verify(jdbcTemplate).query(contains(TENANT + ".classrooms"), any(RowMapper.class));
        verify(jdbcTemplate).query(contains(TENANT + ".exams"), any(RowMapper.class));
    }

    @Test
    @DisplayName("getTenantOverview - tenant'ta hiç trend yoksa boş liste döner")
    void tenantOverview_noRows_returnsEmpty() {
        when(jdbcTemplate.query(anyString(), any(RowMapper.class))).thenReturn(List.of());

        assertThat(toolService.getTenantOverview(TENANT)).isEmpty();
        verify(tenantSchemaService).switchTo(TENANT);
    }

    @Test
    @DisplayName("studentExamPerformance - öğrencinin özet ve ders bazlı bireysel sonuçlarını döndürür")
    void studentExamPerformance_returnsSummaryAndSubjects() {
        UUID studentId = UUID.randomUUID();
        when(jdbcTemplate.query(contains("FROM " + TENANT + ".student_exam_results ser"), any(RowMapper.class),
                eq(studentId), eq(examId)))
                .thenReturn(List.of(new AdminChatToolService.StudentExamPerformance(
                        "Emre Yıldırım", "12-B", "2026 TYT Deneme 2", "2026-11-20",
                        BigDecimal.valueOf(105.75), 120, BigDecimal.valueOf(88.13), 1, 1, List.of())));
        when(jdbcTemplate.query(contains("FROM " + TENANT + ".student_subject_results ssr"), any(RowMapper.class),
                eq(studentId), eq(examId)))
                .thenReturn(List.of(
                        new AdminChatToolService.StudentSubjectResultItem(
                                "TYT Kimya", 7, 0, BigDecimal.valueOf(7.00), 7, BigDecimal.valueOf(100.00)),
                        new AdminChatToolService.StudentSubjectResultItem(
                                "Türkçe", 33, 4, BigDecimal.valueOf(32.00), 40, BigDecimal.valueOf(80.00))));

        AdminChatToolService.StudentExamPerformance perf =
                toolService.studentExamPerformance(TENANT, studentId, examId, null);

        verify(tenantSchemaService).switchTo(TENANT);
        assertThat(perf).isNotNull();
        assertThat(perf.fullName()).isEqualTo("Emre Yıldırım");
        assertThat(perf.totalNet()).isEqualByComparingTo("105.75");
        assertThat(perf.subjects()).hasSize(2);
        assertThat(perf.subjects().get(0).subjectName()).isEqualTo("TYT Kimya");
        assertThat(perf.subjects().get(0).netScore()).isEqualByComparingTo("7.00");
    }
}
