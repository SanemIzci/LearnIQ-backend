package com.learniq.exam.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.learniq.exam.domain.TeacherObservation;
import com.learniq.exam.dto.CreateObservationRequest;
import com.learniq.exam.dto.ObservationResponse;
import com.learniq.exam.dto.UpdateObservationRequest;
import com.learniq.exam.exception.EntityNotFoundException;
import com.learniq.exam.messaging.KafkaAfterCommit;
import com.learniq.exam.repository.TeacherObservationRepository;
import com.learniq.exam.security.AccessControlService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class TeacherObservationService {

    private final TeacherObservationRepository observationRepository;
    private final AccessControlService accessControlService;
    private final ObjectMapper objectMapper;
    private final KafkaTemplate<String, Object> kafkaTemplate;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    public static final String OBSERVATION_TOPIC = "teacher-observations-topic";

    // ── Create ───────────────────────────────────────────────────────────────

    @Transactional
    public ObservationResponse create(
            String tenantId,
            UUID teacherId,
            String role,
            UUID classroomId,
            CreateObservationRequest request) {

        accessControlService.validateClassroomAccess(tenantId, teacherId, role, classroomId);

        TeacherObservation observation = TeacherObservation.builder()
                .teacherId(teacherId)
                .classroomId(classroomId)
                .subjectId(request.getSubjectId())
                .examId(request.getExamId())
                .content(request.getContent().trim())
                .tags(serializeTags(request.getTags()))
                .build();

        TeacherObservation saved = observationRepository.saveAndFlush(observation);
        publishObservationEvent(tenantId, "TEACHER_OBSERVATION_CREATED", saved.getId(), classroomId,
                saved.getVersion() == null ? 0L : saved.getVersion());
        log.info("Gözlem notu oluşturuldu: id={} teacher={} classroom={}", saved.getId(), teacherId, classroomId);
        List<ObservationResponse> enriched = enrichWithDetails(tenantId, List.of(saved));
        return enriched.isEmpty() ? toResponse(saved) : enriched.get(0);
    }

    // ── List ─────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public List<ObservationResponse> listByClassroom(
            String tenantId,
            UUID teacherId,
            String role,
            UUID classroomId) {

        accessControlService.validateClassroomAccess(tenantId, teacherId, role, classroomId);

        List<TeacherObservation> observations = observationRepository
                .findByClassroomIdOrderByCreatedAtDesc(classroomId);

        return enrichWithDetails(tenantId, observations);
    }

    @Transactional(readOnly = true)
    public List<ObservationResponse> listAll(UUID teacherId) {
        return enrichWithDetails(null, observationRepository
                .findByTeacherIdOrderByCreatedAtDesc(teacherId));
    }

    // ── Get ──────────────────────────────────────────────────────────────────

    @Transactional(readOnly = true)
    public ObservationResponse getById(UUID teacherId, UUID observationId) {
        TeacherObservation observation = findOwnedOrThrow(teacherId, observationId);
        List<ObservationResponse> enriched = enrichWithDetails(null, List.of(observation));
        return enriched.isEmpty() ? toResponse(observation) : enriched.get(0);
    }

    // ── Update ───────────────────────────────────────────────────────────────

    @Transactional
    public ObservationResponse update(UUID userId, String role, UUID observationId, UpdateObservationRequest request) {
        TeacherObservation observation = findOwnedOrThrow(userId, role, observationId);

        if (request.getContent() != null && !request.getContent().isBlank()) {
            observation.setContent(request.getContent().trim());
        }
        if (request.getSubjectId() != null) {
            observation.setSubjectId(request.getSubjectId());
        }
        if (request.getExamId() != null) {
            observation.setExamId(request.getExamId());
        }
        if (request.getTags() != null) {
            observation.setTags(serializeTags(request.getTags()));
        }

        TeacherObservation saved = observationRepository.saveAndFlush(observation);
        String tenantSchema = com.learniq.common.tenant.TenantContext.getCurrentTenant();
        publishObservationEvent(tenantSchema, "TEACHER_OBSERVATION_UPDATED", observationId, saved.getClassroomId(),
                saved.getVersion() == null ? 0L : saved.getVersion());
        log.info("Gözlem notu güncellendi: id={}", observationId);
        List<ObservationResponse> enriched = enrichWithDetails(null, List.of(saved));
        return enriched.isEmpty() ? toResponse(saved) : enriched.get(0);
    }

    @Transactional
    public ObservationResponse update(UUID teacherId, UUID observationId, UpdateObservationRequest request) {
        return update(teacherId, "TEACHER", observationId, request);
    }

    // ── Delete ───────────────────────────────────────────────────────────────

    @Transactional
    public void delete(UUID userId, String role, UUID observationId) {
        TeacherObservation observation = findOwnedOrThrow(userId, role, observationId);

        String tenantSchema = com.learniq.common.tenant.TenantContext.getCurrentTenant();
        long nextVersion = (observation.getVersion() == null ? 0L : observation.getVersion()) + 1L;
        observationRepository.delete(observation);
        publishObservationEvent(tenantSchema, "TEACHER_OBSERVATION_DELETED", observationId, observation.getClassroomId(),
                nextVersion);
        log.info("Gözlem notu silindi: id={}", observationId);
    }

    @Transactional
    public void delete(UUID teacherId, UUID observationId) {
        delete(teacherId, "TEACHER", observationId);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private void publishObservationEvent(String tenantSchema, String eventType, UUID observationId,
                                         UUID classroomId, long aggregateVersion) {
        // regex doğrulama(validasyon) yayından önce: kötü şema adı ile event üretme
        com.learniq.common.tenant.TenantSchemaValidator.requireValid(tenantSchema);

        Map<String, Object> payload = new HashMap<>();
        payload.put("observationId", observationId.toString());
        if (classroomId != null) {
            payload.put("classroomId", classroomId.toString());
        }

        Map<String, Object> event = com.learniq.common.messaging.RagEvent.envelope(
                eventType, tenantSchema, observationId.toString(), aggregateVersion, payload);

        // Partition key = aggregateId → aynı gözlemin eventleri sıralı işlenir.
        KafkaAfterCommit.send(kafkaTemplate, OBSERVATION_TOPIC, observationId.toString(), event);
        log.info("Gözlem olayı kuyruğa alındı: {} id={} version={}", eventType, observationId, aggregateVersion);
    }

    private TeacherObservation findOwnedOrThrow(UUID teacherId, String role, UUID observationId) {
        if ("ADMIN".equals(role) || "SUPER_ADMIN".equals(role)) {
            return observationRepository.findById(observationId)
                    .orElseThrow(() -> new EntityNotFoundException("TeacherObservation", observationId));
        }
        return observationRepository.findByIdAndTeacherId(observationId, teacherId)
                .orElseThrow(() -> new EntityNotFoundException("TeacherObservation", observationId));
    }

    private TeacherObservation findOwnedOrThrow(UUID teacherId, UUID observationId) {
        return findOwnedOrThrow(teacherId, "TEACHER", observationId);
    }

    private String serializeTags(List<String> tags) {
        if (tags == null || tags.isEmpty()) return null;
        try {
            return objectMapper.writeValueAsString(tags);
        } catch (JsonProcessingException e) {
            log.warn("Tags serialize edilemedi, null olarak kaydediliyor", e);
            return null;
        }
    }

    private List<String> deserializeTags(String tagsJson) {
        if (tagsJson == null || tagsJson.isBlank()) return Collections.emptyList();
        try {
            return objectMapper.readValue(tagsJson, new TypeReference<List<String>>() {});
        } catch (JsonProcessingException e) {
            log.warn("Tags deserialize edilemedi: {}", tagsJson, e);
            return Collections.emptyList();
        }
    }

    ObservationResponse toResponse(TeacherObservation obs) {
        return ObservationResponse.builder()
                .id(obs.getId())
                .teacherId(obs.getTeacherId())
                .classroomId(obs.getClassroomId())
                .subjectId(obs.getSubjectId())
                .examId(obs.getExamId())
                .content(obs.getContent())
                .tags(deserializeTags(obs.getTags()))
                .createdAt(obs.getCreatedAt())
                .updatedAt(obs.getUpdatedAt())
                .build();
    }

    private List<ObservationResponse> enrichWithDetails(String tenantId, List<TeacherObservation> observations) {
        if (observations == null || observations.isEmpty()) {
            return Collections.emptyList();
        }

        Map<UUID, UserSummary> userMap = new HashMap<>();
        Map<UUID, String> subjectMap = new HashMap<>();

        if (jdbcTemplate != null) {
            String effectiveTenant = tenantId != null && !tenantId.isBlank()
                    ? tenantId
                    : com.learniq.common.tenant.TenantContext.getCurrentTenant();
            if (effectiveTenant != null && !effectiveTenant.isBlank()) {
                try {
                    String schema = com.learniq.common.tenant.TenantSchemaValidator.requireValid(effectiveTenant);

                    Set<UUID> teacherIds = observations.stream()
                            .map(TeacherObservation::getTeacherId)
                            .filter(java.util.Objects::nonNull)
                            .collect(Collectors.toSet());

                    if (!teacherIds.isEmpty()) {
                        String inSql = String.join(",", Collections.nCopies(teacherIds.size(), "?"));
                        String sql = "SELECT id, full_name, username, role FROM %s.users WHERE id IN (%s)".formatted(schema, inSql);
                        jdbcTemplate.query(sql, rs -> {
                            UUID id = UUID.fromString(rs.getString("id"));
                            String fullName = rs.getString("full_name");
                            String username = rs.getString("username");
                            String role = rs.getString("role");
                            userMap.put(id, new UserSummary(fullName, username, role));
                        }, teacherIds.toArray());
                    }

                    Set<UUID> subjectIds = observations.stream()
                            .map(TeacherObservation::getSubjectId)
                            .filter(java.util.Objects::nonNull)
                            .collect(Collectors.toSet());

                    if (!subjectIds.isEmpty()) {
                        String inSql = String.join(",", Collections.nCopies(subjectIds.size(), "?"));
                        String sql = "SELECT id, name FROM %s.subjects WHERE id IN (%s)".formatted(schema, inSql);
                        jdbcTemplate.query(sql, rs -> {
                            UUID id = UUID.fromString(rs.getString("id"));
                            String name = rs.getString("name");
                            subjectMap.put(id, name);
                        }, subjectIds.toArray());
                    }
                } catch (Exception e) {
                    log.warn("Teacher or subject details could not be queried: {}", e.getMessage());
                }
            }
        }

        return observations.stream().map(obs -> {
            ObservationResponse res = toResponse(obs);
            UserSummary user = userMap.get(obs.getTeacherId());
            if (user != null) {
                res.setTeacherName(user.fullName != null && !user.fullName.isBlank() ? user.fullName : user.username);
                res.setTeacherRole(user.role);
            }
            if (obs.getSubjectId() != null) {
                res.setSubjectName(subjectMap.get(obs.getSubjectId()));
            }
            return res;
        }).collect(Collectors.toList());
    }

    private record UserSummary(String fullName, String username, String role) {}
}
