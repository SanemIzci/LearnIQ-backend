package com.learniq.exam.service;

import com.learniq.exam.domain.AiReport;
import com.learniq.exam.domain.Exam;
import com.learniq.exam.domain.ExamTypeSubjectRule;
import com.learniq.exam.domain.StudentExamResult;
import com.learniq.exam.domain.StudentSubjectResult;
import com.learniq.exam.dto.AiReportResponseDto;
import com.learniq.exam.exception.EntityNotFoundException;
import com.learniq.exam.repository.AiReportRepository;
import com.learniq.exam.repository.ExamTypeSubjectRuleRepository;
import com.learniq.exam.repository.StudentExamResultRepository;
import com.learniq.exam.repository.StudentSubjectResultRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class AiReportService {

    private final AiReportRepository aiReportRepository;
    private final StudentExamResultRepository examResultRepository;
    private final StudentSubjectResultRepository subjectResultRepository;
    private final ExamTypeSubjectRuleRepository ruleRepository;
    private final DataFingerprintService fingerprintService;
    private final KafkaTemplate<String, Object> kafkaTemplate;

    @Transactional
    public AiReportResponseDto requestReport(UUID examId, UUID studentId) {
        StudentExamResult examResult = examResultRepository.findByExamIdAndStudentId(examId, studentId)
                .orElseThrow(() -> new EntityNotFoundException("Result", studentId));

        if (examResult.getExam().getStatus() != Exam.ExamStatus.FINALIZED || examResult.getStatus() != StudentExamResult.ResultStatus.APPROVED) {
            throw new IllegalStateException("Sınav onaylanmadan veya sonlandırılmadan yapay zeka raporu alınamaz.");
        }

        List<StudentSubjectResult> subjectResults = subjectResultRepository.findByStudentIdAndExamId(studentId, examId);
        
        String dataPayload = buildDataPayload(examResult, subjectResults);
        String dataHash = fingerprintService.generateHash(dataPayload);

        // 1. Öğrencinin zaten bu veriyle bir raporu var mı?
        Optional<AiReport> existingOwnReport = aiReportRepository.findByStudentIdAndDataHash(studentId, dataHash);
        if (existingOwnReport.isPresent()) {
            AiReport existing = existingOwnReport.get();
            if (existing.getStatus() != AiReport.ReportStatus.FAILED) {
                return mapToDto(existing);
            }
            // Önceki rapor üretimi başarısız olduysa kaydı PENDING'e çekip Kafka'ya yeniden gönder.
            existing.setStatus(AiReport.ReportStatus.PENDING);
            existing.setSummary(null);
            existing.setS3Key(null);
            existing.setCompletedAt(null);
            existing = aiReportRepository.save(existing);
            publishReportRequestEvent(existing, studentId, dataPayload);
            log.info("Başarısız AI Rapor yeniden kuyruğa alındı. reportId={}, Hash: {}", existing.getId(), dataHash);
            return mapToDto(existing);
        }

        // 2. Başka bir öğrencinin aynı netlerle (aynı hash) hazırlanmış raporu var mı?
        Optional<AiReport> existingGlobalReadyReport = aiReportRepository.findFirstReadyByDataHash(dataHash);
        if (existingGlobalReadyReport.isPresent()) {
            log.info("Aynı nete sahip farklı bir öğrencinin raporu kopyalanıyor. Hash: {}", dataHash);
            AiReport cloned = AiReport.builder()
                    .studentId(studentId)
                    .dataHash(dataHash)
                    .status(AiReport.ReportStatus.READY)
                    .s3Key(existingGlobalReadyReport.get().getS3Key())
                    .summary(existingGlobalReadyReport.get().getSummary())
                    .examCount(1) // İleride birden fazla sınavı birleştiren raporlar için arttırılabilir
                    .completedAt(LocalDateTime.now())
                    .build();
            
            aiReportRepository.save(cloned);
            return mapToDto(cloned);
        }

        // 3. Yeni bir rapor talebi oluştur
        AiReport newReport = AiReport.builder()
                .studentId(studentId)
                .dataHash(dataHash)
                .status(AiReport.ReportStatus.PENDING)
                .build();
        newReport = aiReportRepository.save(newReport);

        publishReportRequestEvent(newReport, studentId, dataPayload);

        log.info("Yeni AI Rapor talebi oluşturuldu. Hash: {}", dataHash);
        return mapToDto(newReport);
    }

    private void publishReportRequestEvent(AiReport report, UUID studentId, String dataPayload) {
        Map<String, Object> event = new HashMap<>();
        event.put("eventType", "AI_REPORT_REQUESTED");
        event.put("reportId", report.getId().toString());
        event.put("studentId", studentId.toString());
        event.put("tenantId", com.learniq.common.tenant.TenantContext.getCurrentTenant());
        event.put("payloadData", dataPayload);
        com.learniq.exam.messaging.KafkaAfterCommit.send(kafkaTemplate, "ai-requests-topic", event);
    }

    @Transactional(readOnly = true)
    public AiReportResponseDto getReportStatus(UUID examId, UUID studentId) {
        StudentExamResult examResult = examResultRepository.findByExamIdAndStudentId(examId, studentId)
                .orElseThrow(() -> new EntityNotFoundException("Result", studentId));

        List<StudentSubjectResult> subjectResults = subjectResultRepository.findByStudentIdAndExamId(studentId, examId);
        String dataPayload = buildDataPayload(examResult, subjectResults);
        String dataHash = fingerprintService.generateHash(dataPayload);

        AiReport report = aiReportRepository.findByStudentIdAndDataHash(studentId, dataHash)
                .orElseThrow(() -> new EntityNotFoundException("AiReport", examId));

        return mapToDto(report);
    }

    @Transactional(readOnly = true)
    public AiReport getReportEntity(UUID reportId) {
        return aiReportRepository.findById(reportId)
                .orElseThrow(() -> new EntityNotFoundException("AiReport", reportId));
    }

    @Transactional(readOnly = true)
    public AiReportResponseDto getReportById(UUID reportId) {
        return mapToDto(getReportEntity(reportId));
    }

    public AiReportResponseDto mapToDto(AiReport report) {
        String statusStr = report.getStatus() != null ? report.getStatus().name() : "PENDING";
        return AiReportResponseDto.builder()
                .id(report.getId() != null ? report.getId().toString() : null)
                .status(statusStr)
                .summary(report.getSummary())
                .s3Key(report.getS3Key())
                .requestedAt(report.getRequestedAt())
                .completedAt(report.getCompletedAt())
                .build();
    }

    private String buildDataPayload(StudentExamResult examResult, List<StudentSubjectResult> subjectResults) {
        // Deterministic serialization of exam performance (soru sayısı + başarı yüzdesi dahil)
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "Total:%.2f|Percentile:%.2f",
                examResult.getTotalScore(), examResult.getPercentile()));

        Map<UUID, Integer> questionCounts = new HashMap<>();
        if (ruleRepository != null && examResult.getExam() != null && examResult.getExam().getExamType() != null) {
            List<ExamTypeSubjectRule> rules = ruleRepository.findByExamType(examResult.getExam().getExamType());
            if (rules != null) {
                for (ExamTypeSubjectRule rule : rules) {
                    if (rule.getSubjectId() != null && rule.getQuestionCount() != null && rule.getQuestionCount() > 0) {
                        questionCounts.put(rule.getSubjectId(), rule.getQuestionCount());
                    }
                }
            }
        }

        // Sort subjects by name to ensure consistent order
        List<StudentSubjectResult> sortedSubjects = subjectResults.stream()
                .sorted(Comparator.comparing(s -> s.getSubject().getName()))
                .collect(Collectors.toList());

        for (StudentSubjectResult sr : sortedSubjects) {
            UUID subjectId = sr.getSubject() != null ? sr.getSubject().getId() : null;
            Integer qCount = subjectId != null ? questionCounts.get(subjectId) : null;
            if (qCount != null && qCount > 0 && sr.getNetScore() != null) {
                BigDecimal successRate = sr.getNetScore()
                        .multiply(BigDecimal.valueOf(100))
                        .divide(BigDecimal.valueOf(qCount), 2, RoundingMode.HALF_UP);
                sb.append(String.format(Locale.ROOT, "|%s:C%dW%dN%.2f/%d(%%%.2f)",
                        sr.getSubject().getName(),
                        sr.getCorrectCount(),
                        sr.getWrongCount(),
                        sr.getNetScore(),
                        qCount,
                        successRate));
            } else {
                sb.append(String.format(Locale.ROOT, "|%s:C%dW%dN%.2f",
                        sr.getSubject().getName(),
                        sr.getCorrectCount(),
                        sr.getWrongCount(),
                        sr.getNetScore()));
            }
        }
        return sb.toString();
    }
}
