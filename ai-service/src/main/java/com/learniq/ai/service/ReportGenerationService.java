package com.learniq.ai.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.learniq.ai.config.ChatClientConfig;
import com.learniq.common.dto.ExamPerformanceDto;
import com.learniq.common.dto.StudentTrendReportDto;
import com.learniq.common.event.AiReportRequestedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ReportGenerationService {

    private final ChatClient chatClient;
    private final S3Client s3Client;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final ObjectMapper objectMapper;

    @Value("${aws.s3.bucket-name}")
    private String bucketName;

    @Value("${ai.chat.fallback-models:}")
    private List<String> fallbackModels = List.of();

    /**
     * Legacy/Trend AI Report generation (Yol B: Analytics flow)
     */
    public void generateAndSaveReport(AiReportRequestedEvent event) {
        log.info("Starting AI trend report generation for student: {} in tenant: {}", event.getStudentId(), event.getTenantId());
        
        String prompt = buildPrompt(event.getTrendData());

        log.debug("Prompt built: \n{}", prompt);

        String aiResponse = callWithFallback(prompt);

        log.info("AI report generated successfully. Length: {}", aiResponse.length());

        uploadToS3(event.getTenantId(), event.getStudentId().toString(), aiResponse);
    }

    /**
     * On-demand Exam AI Report generation (Yol A: Student Module flow)
     */
    public void generateAndSaveExamReport(Map<String, Object> event) {
        String reportId = (String) event.get("reportId");
        String studentId = (String) event.get("studentId");
        String tenantId = (String) event.getOrDefault("tenantId", "public");
        String payloadData = (String) event.get("payloadData");

        log.info("Starting on-demand exam AI report generation. reportId: {}, studentId: {}, tenantId: {}",
                reportId, studentId, tenantId);

        String prompt = buildExamPrompt(studentId, payloadData);

        String aiResponse = callWithFallback(prompt);

        log.info("AI exam report generated successfully for reportId: {}. Length: {}", reportId, aiResponse.length());

        String s3Key = uploadToS3(tenantId, studentId, aiResponse);
        String summary = extractSummary(aiResponse);

        publishCompletedEvent(reportId, s3Key, summary, studentId, tenantId);
    }

    private String callWithFallback(String prompt) {
        try {
            return chatClient.prompt()
                    .user(prompt)
                    .call()
                    .content();
        } catch (RuntimeException primaryError) {
            if (!ChatClientConfig.isRetryableProviderError(primaryError)) {
                throw primaryError;
            }
            RuntimeException lastError = primaryError;
            if (fallbackModels != null) {
                for (String fallbackModel : fallbackModels) {
                    if (fallbackModel == null || fallbackModel.isBlank()) {
                        continue;
                    }
                    String trimmed = fallbackModel.trim();
                    log.warn("Birincil AI modeli gecici hata verdi ({}); yedek model deneniyor: {}",
                            lastError.getMessage(), trimmed);
                    try {
                        return chatClient.prompt()
                                .user(prompt)
                                .options(OpenAiChatOptions.builder().withModel(trimmed).build())
                                .call()
                                .content();
                    } catch (RuntimeException fallbackError) {
                        if (!ChatClientConfig.isRetryableProviderError(fallbackError)) {
                            throw fallbackError;
                        }
                        lastError = fallbackError;
                    }
                }
            }
            throw lastError;
        }
    }

    private void publishCompletedEvent(String reportId, String s3Key, String summary, String studentId, String tenantId) {
        Map<String, Object> completedEvent = new HashMap<>();
        completedEvent.put("eventType", "AI_REPORT_COMPLETED");
        completedEvent.put("status", "COMPLETED");
        completedEvent.put("reportId", reportId);
        completedEvent.put("s3Key", s3Key);
        completedEvent.put("summary", summary);
        completedEvent.put("studentId", studentId);
        completedEvent.put("tenantId", tenantId);

        try {
            String jsonPayload = objectMapper.writeValueAsString(completedEvent);
            kafkaTemplate.send("ai-report-completed", reportId, jsonPayload);
            log.info("Published ai-report-completed event for reportId: {}, s3Key: {}", reportId, s3Key);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize ai-report-completed event for reportId: {}", reportId, e);
        }
    }

    public void publishFailedEvent(String reportId, String studentId, String tenantId, String userSafeError) {
        if (reportId == null) return;
        Map<String, Object> failedEvent = new HashMap<>();
        failedEvent.put("eventType", "AI_REPORT_FAILED");
        failedEvent.put("status", "FAILED");
        failedEvent.put("reportId", reportId);
        failedEvent.put("studentId", studentId);
        failedEvent.put("tenantId", tenantId);
        // Güvenli kullanıcı mesajı; hassas sistem detayları, API anahtarları veya stack trace asla sızdırılmaz
        failedEvent.put("error", userSafeError != null && !userSafeError.isBlank() ? userSafeError : "Rapor oluşturulamadı.");

        try {
            String jsonPayload = objectMapper.writeValueAsString(failedEvent);
            kafkaTemplate.send("ai-report-completed", reportId, jsonPayload);
            log.info("Published ai-report-completed failure event for reportId: {}", reportId);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize ai-report-completed failure event for reportId: {}", reportId, e);
        }
    }

    private String buildExamPrompt(String studentId, String payloadData) {
        StringBuilder sb = new StringBuilder();
        sb.append("Sen uzman bir akademik danışman ve sınav koçusun. ");
        sb.append("Öğrencinin aşağıdaki deneme sınavı sonucunu ve ders bazlı performans dağılımını analiz et:\n\n");
        sb.append("Performans Verisi: ").append(payloadData).append("\n\n");
        sb.append("Lütfen tamamen TÜRKÇE ve Markdown formatında, motive edici, somut ve analitik bir geri bildirim raporu hazırla (Öğrenci ID gibi teknik kimlikleri raporda asla gösterme):\n");
        sb.append("ÖNEMLİ KURAL: Dersler arası başarı karşılaştırması yaparken (en güçlü / en zayıf ders belirlerken) ASLA yalnızca ham netleri karşılaştırma; her dersin soru sayısı farklıdır (ör. 20 soruda 16 net = %80 başarı, 40 soruda 28 net = %70 başarıdan daha yüksektir). Mutlaka soru sayısına oranlanmış **başarı yüzdesini (%)** esas al ve her derste net + soru sayısı + başarı yüzdesini birlikte belirt.\n");
        sb.append("1. **Genel Değerlendirme**: Genel başarı ve yüzdelik dilim hakkında 1-2 cümlelik özet.\n");
        sb.append("2. **Ders Bazlı Analiz**: Güçlü yönler, geliştirilmesi gereken dersler ve doğru/yanlış dengesi.\n");
        sb.append("3. **Eylem Planı ve Çalışma Önerileri**: Gelecek denemeler için somut çalışma ve net artırma tavsiyeleri.\n");
        return sb.toString();
    }

    private String extractSummary(String content) {
        if (content == null || content.isBlank()) {
            return "Rapor hazırlandı.";
        }
        return content.strip();
    }

    private String buildPrompt(StudentTrendReportDto trendData) {
        StringBuilder sb = new StringBuilder();
        sb.append("You are an expert academic advisor for a Test Prep Academy. ");
        sb.append("Analyze the following student's exam history and provide a personalized, encouraging, yet analytical report.\n");
        sb.append("Identify their strengths, weaknesses, and a suggested study plan.\n\n");
        sb.append("Format the report in Markdown.\n\n");

        sb.append("Student ID: ").append(trendData.getStudentId()).append("\n");
        sb.append("Total Exams Taken: ").append(trendData.getTotalExamsTaken()).append("\n\n");

        sb.append("Exam History:\n");
        for (ExamPerformanceDto exam : trendData.getExamHistory()) {
            sb.append(String.format("- Exam: %s (%s) on %s\n", exam.getExamTitle(), exam.getExamType(), exam.getExamDate()));
            sb.append(String.format("  Score: %s, Class Rank: %d, School Rank: %d\n", exam.getTotalScore(), exam.getClassRank(), exam.getSchoolRank()));
            
            String subjects = exam.getSubjectScores().stream()
                    .map(s -> String.format("%s (Net: %s)", s.getSubjectName(), s.getNetScore()))
                    .collect(Collectors.joining(", "));
            sb.append("  Subjects: ").append(subjects).append("\n");
        }

        return sb.toString();
    }

    private String uploadToS3(String tenantId, String studentId, String content) {
        String timestamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String objectKey = String.format("reports/%s/student_%s_%s.md", tenantId, studentId, timestamp);

        PutObjectRequest putObjectRequest = PutObjectRequest.builder()
                .bucket(bucketName)
                .key(objectKey)
                .contentType("text/markdown")
                .build();

        s3Client.putObject(putObjectRequest, RequestBody.fromBytes(content.getBytes(StandardCharsets.UTF_8)));
        log.info("Report uploaded to S3: s3://{}/{}", bucketName, objectKey);
        return objectKey;
    }
}
