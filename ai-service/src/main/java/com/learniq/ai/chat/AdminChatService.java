package com.learniq.ai.chat;

import com.learniq.ai.dto.AdminChatRequest;
import com.learniq.ai.dto.AdminChatResponse;
import com.learniq.ai.rag.RagDocumentRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Admin RAG chat orkestrasyonu (hibrit):
 * 1. Semantik: kullanıcının sorusu embedding edilip rag_documents'ta aranır,
 *    eşikten geçen dokümanlar bağlam bloğu olarak prompt'a eklenir.
 * 2. Sayısal: getClassSubjectTrend / getAtRiskStudents / compareClassrooms /
 *    getTenantOverview FunctionCallback'leri canlı SQL fact okur (LLM sayı uyduramaz).
 *
 * Tenant izolasyonu: retrieval + her üç tool istekten parametre olarak gelen
 * doğrulanmış kiracı şeması üzerinde çalışır; chat connection'ları paylaşımlı
 * olduğundan isteğe özel kapanışımlarla tool bağlanır.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AdminChatService {

    static final String SYSTEM_PROMPT = """
            Sen LearnIQ eğitim analitiği platformunun ADMIN asistanısın. Görevin: yöneticinin \
            yazılı sorusunu, sağlanan semantik bağlamı ve araçları kullanarak Türkçe yanıtlamak.

            KURALLAR:
            1. Sayısal soru (net, katılım, trend, en güçlü/en zayıf ders, öğrenci performansı, sınıf karşılaştırması, \
            genel durum) görürsen SEMANTİK BAĞLAM dolu olsa bile mutlaka ilgili aracı (getClassSubjectTrend, \
            compareClassrooms veya getTenantOverview) çağır; çünkü semantik bağlamda yalnızca en yakın birkaç doküman \
            bulunur ve bazı dersler eksik kalabilir. ASLA sayı uydurma.
            2. Sadece SEMANTİK BAĞLAM bölümünde verilen bilgiyle veya araç sonuçlarıyla yanıt ver; \
            veri yoksa "Veri yok" de.
            3. Araç sonuçlarında verilen öğrenci adları dışında kimlik verisi üretme.
            4. Yanıtını akıcı, hatasız Türkçe ile anlaşılır ve net tut. Aynı veriyi iki ayrı tabloda TEKRARLAMA: \
            tek, temiz bir Markdown tablosu ve altında en fazla 2-3 maddelik kısa bir özet yaz.
            5. ASLA yazılımsal teknik terimler, backend kod/fonksiyon isimleri (ör. getClassSubjectTrend, \
            getTenantOverview), dahili etiketler (CLASS_ANALYSIS_FACT, TEACHER_OBSERVATION, SEMANTİK BAĞLAM) \
            veya UUID kimlikleri (ör. 34846d3e-...) kullanıcıya gösterme.
            6. Sınıf/ders sorudan sistem tarafından otomatik çözümlenir; kullanıcıdan asla kimlik (ID/UUID) \
            isteme, araçları kimlik vermeden çağır.
            7. Öğretmen gözlemi, neden/yorum gibi niteliksel sorularda SEMANTİK BAĞLAM'ı, sayısal sorularda \
            araç sonuçlarını kullan.
            8. Yanıt metninin sonuna teknik 'Kaynak: araç çıktıları...' gibi yazılımsal referanslar ekleme. \
            Kaynak belirtilmesi gerekirse yalnızca insanların anlayacağı doğal adları (ör. "2026 TYT Deneme 2") kullan.
            9. Dersler arası başarı karşılaştırması yaparken (en güçlü / en zayıf ders vb.) ASLA yalnızca \
            ham netleri karşılaştırma; her dersin soru sayısı farklı olduğundan (ör. TYT Matematik 40, TYT Fizik 7 soru) \
            mutlaka **başarı yüzdesini (net / soru sayısı × 100)** esas al. Tabloda net, soru sayısı ve başarı yüzdesini \
            daima `%` işaretiyle (ör. `31.15 / 40`, `%77.88`) göster.
            """;

    private static final java.util.regex.Pattern NUMERIC_QUESTION = java.util.regex.Pattern.compile(
            "(?iu)(net|ortalama|trend|katılım|katilim|zayıf|zayif|güçlü|guclu|karşılaştır|karsilastir|öğrenci|ogrenci|başarı|basari|sıralama|siralama|puan|özet|ozet|genel durum|listele)");

    private static final java.util.regex.Pattern TRAILING_SOURCE_LINE = java.util.regex.Pattern.compile(
            "(?imu)^[\\s*>_\\-]*kaynak(?:lar)?\\s*:.*$");

    private static final java.util.regex.Pattern TOOL_NAME_LEAK = java.util.regex.Pattern.compile(
            "(?i)\\s*\\(\\s*(?:getClassSubjectTrend|getAtRiskStudents|compareClassrooms|getTenantOverview|CLASS_ANALYSIS_FACT|TEACHER_OBSERVATION|SEMANTİK\\s*BAĞLAM|araç\\s*çıktı(?:sı|ları))\\s*\\)");

    private final ChatClient chatClient;
    private final RagRetrievalService ragRetrievalService;
    private final AdminChatToolService toolService;
    private final ChatEntityResolver entityResolver;

    public AdminChatResponse chat(String tenantSchema, AdminChatRequest request) {
        // 1) LLM'den önce: mesajdaki sınıf/ders adlarını deterministik olarak kimliğe çöz.
        ChatEntityResolver.Resolved resolved = entityResolver.resolve(tenantSchema, request.message());
        UUID classroomId = request.classroomId() != null ? request.classroomId() : resolved.singleClassroomId();
        UUID subjectId = request.subjectId() != null ? request.subjectId() : resolved.singleSubjectId();
        UUID examId = request.examId();
        log.info("Admin chat kapsamı: sınıf={} ders={}",
                names(resolved.classrooms()), names(resolved.subjects()));

        // 2) Semantik bağlam (yalnız yorumlayıcı/niteliksel bilgi için).
        List<RagDocumentRepository.RagHit> context = ragRetrievalService.retrieve(
                tenantSchema, request.message(), classroomId, subjectId);

        String userPrompt = buildUserPrompt(request, context) + buildScopeNote(resolved);
        log.info("Admin chat: tenant={} bağlam={} adet doküman", tenantSchema, context.size());

        // 3) Sayısal gerçekler: araçlar, çözümlenen kapsamı sunucu tarafında uygular.
        AtomicInteger toolCalls = new AtomicInteger();
        String answer = callModel(tenantSchema, userPrompt, resolved, classroomId, subjectId, examId, toolCalls);

        // 4) Doğrulama: sayısal/karşılaştırmalı soruda hiç araç çağrılmadı → bir kez zorla yeniden dene.
        //    (RAG top-k=5 yalnızca bir alt kümeyi getirebilir; 9 branşlı sınavlarda eksik dersle yanlış
        //     en güçlü/en zayıf çıkarımı yapılmasını önlemek için bağlam dolu olsa da araç zorlanır.)
        if (toolCalls.get() == 0 && NUMERIC_QUESTION.matcher(request.message()).find()) {
            log.warn("Sayısal soruda araç çağrılmadı (bağlam={} doküman); araç çağırması istenerek yeniden deneniyor.",
                    context.size());
            answer = callModel(tenantSchema,
                    userPrompt + "\n\nUYARI: Bu soru sayısal veri / ders karşılaştırması içeriyor. "
                            + "Yukarıdaki semantik bağlam yalnızca kısmi bir alt küme olabilir; tüm dersleri eksiksiz görmek "
                            + "için yanıtlamadan önce uygun aracı (parametreleri boş bırakarak) mutlaka çağır.",
                    resolved, classroomId, subjectId, examId, toolCalls);
            log.info("Yeniden denemede araç çağrısı sayısı: {}", toolCalls.get());
        }

        return new AdminChatResponse(sanitizeAnswer(answer), AdminChatResponse.ChatSource.from(context));
    }

    /**
     * Modelin sistem prompt'una rağmen metin sonuna eklediği 'Kaynak: ...' satırlarını
     * ve parantez içi teknik araç adı sızıntılarını temizler.
     */
    static String sanitizeAnswer(String answer) {
        if (answer == null || answer.isBlank()) {
            return answer;
        }
        String cleaned = TRAILING_SOURCE_LINE.matcher(answer).replaceAll("");
        cleaned = TOOL_NAME_LEAK.matcher(cleaned).replaceAll("");
        cleaned = cleaned.replace("Araç/Öğretmen Aksiyonu:", "Öğretmen Aksiyonu:");
        return cleaned.strip();
    }

    private String callModel(String tenantSchema, String userPrompt, ChatEntityResolver.Resolved resolved,
                             UUID classroomId, UUID subjectId, UUID examId, AtomicInteger toolCalls) {
        return chatClient.prompt()
                .system(SYSTEM_PROMPT)
                .user(userPrompt)
                .function("getClassSubjectTrend",
                        "Bir sınıfın seçilen denemedeki ders bazlı ortalamalarını döndürür: "
                                + "ortalama net, katılım, önceki denemeye göre delta ve trend yönü. "
                                + "Parametreler opsiyoneldir: sınıf/ders sorudan otomatik belirlenir, "
                                + "examId verilmezse sınıfın son denemesi kullanılır. Kimlik uydurma.",
                        new Function<AdminChatToolService.TrendFilter, List<AdminChatToolService.ClassroomSubjectTrend>>() {
                            @Override
                            public List<AdminChatToolService.ClassroomSubjectTrend> apply(AdminChatToolService.TrendFilter filter) {
                                toolCalls.incrementAndGet();
                                UUID c = pick(classroomId, filter == null ? null : filter.classroomId());
                                UUID e = pick(examId, filter == null ? null : filter.examId());
                                UUID s = pick(subjectId, filter == null ? null : filter.subjectId());
                                log.info("Tool çağrısı: getClassSubjectTrend sınıf={} ders={} deneme={}", c, s, e);
                                return toolService.classSubjectTrends(tenantSchema, c, e, s);
                            }
                        })
                .function("getAtRiskStudents",
                        "Bir sınıfta deneme sonucu ortalama net'i belirtilen eşiğin altında kalan "
                                + "öğrencileri döndürür (zayıf öğrenci listesi). Sınıf sorudan otomatik belirlenir; "
                                + "examId verilmezse son deneme, eşik verilmezse varsayılan eşik kullanılır.",
                        new Function<AdminChatToolService.AtRiskFilter, List<AdminChatToolService.AtRiskStudent>>() {
                            @Override
                            public List<AdminChatToolService.AtRiskStudent> apply(AdminChatToolService.AtRiskFilter filter) {
                                toolCalls.incrementAndGet();
                                UUID c = pick(classroomId, filter == null ? null : filter.classroomId());
                                UUID e = pick(examId, filter == null ? null : filter.examId());
                                Double threshold = filter == null ? null : filter.netThreshold();
                                log.info("Tool çağrısı: getAtRiskStudents sınıf={} deneme={} eşik={}", c, e, threshold);
                                return toolService.atRiskStudents(tenantSchema, c, e, threshold);
                            }
                        })
                .function("compareClassrooms",
                        "Birden fazla sınıfı aynı deneme üzerinden karşılaştırır: sınıf ortalama "
                                + "net'i ile en güçlü ve en zayıf derslerini döndürür. Sorudaki sınıflar "
                                + "otomatik belirlenir.",
                        new Function<AdminChatToolService.ComparisonFilter, List<AdminChatToolService.ClassroomComparison>>() {
                            @Override
                            public List<AdminChatToolService.ClassroomComparison> apply(AdminChatToolService.ComparisonFilter filter) {
                                toolCalls.incrementAndGet();
                                List<UUID> ids = !resolved.classrooms().isEmpty()
                                        ? resolved.classrooms().stream().map(ChatEntityResolver.Named::id).toList()
                                        : (filter == null ? null : filter.classroomIds());
                                UUID e = pick(examId, filter == null ? null : filter.examId());
                                log.info("Tool çağrısı: compareClassrooms sınıflar={} deneme={}", ids, e);
                                return toolService.compareClassrooms(tenantSchema, ids, e);
                            }
                        })
                .function("getTenantOverview",
                        "Tenant (kurum) geneli özet dashboard döndürür: her sınıfın son denemesindeki "
                                + "ortalama net, katılım oranı, en güçlü ve en zayıf dersleri ile "
                                + "UP/DOWN/STABLE trend sayıları. Genel durum sorularında kullan.",
                        new Function<AdminChatToolService.TenantOverviewFilter, List<AdminChatToolService.TenantClassroomOverview>>() {
                            @Override
                            public List<AdminChatToolService.TenantClassroomOverview> apply(AdminChatToolService.TenantOverviewFilter filter) {
                                toolCalls.incrementAndGet();
                                log.info("Tool çağrısı: getTenantOverview");
                                return toolService.getTenantOverview(tenantSchema);
                            }
                        })
                .call()
                .content();
    }

    /** Sunucu tarafında çözümlenen/istekten gelen değer, modelin ürettiğinden önceliklidir. */
    private static UUID pick(UUID serverResolved, UUID modelSupplied) {
        return serverResolved != null ? serverResolved : modelSupplied;
    }

    private static String names(List<ChatEntityResolver.Named> list) {
        return list.stream().map(ChatEntityResolver.Named::name).toList().toString();
    }

    /** Çözümlenen kapsam notu: yalnız doğal adlar (UUID içermez). */
    static String buildScopeNote(ChatEntityResolver.Resolved resolved) {
        if (resolved.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\nÇÖZÜMLENEN KAPSAM (sistem tarafından belirlendi):");
        if (!resolved.classrooms().isEmpty()) {
            sb.append(" sınıf=").append(names(resolved.classrooms()));
        }
        if (!resolved.subjects().isEmpty()) {
            sb.append(" ders=").append(names(resolved.subjects()));
        }
        sb.append("\nBu kapsam araçlara otomatik uygulanır; araçları kimlik vermeden çağır, kimlik isteme.\n");
        return sb.toString();
    }

    /** Çekirdek prompt üretimi; test edilebilirliği için package-private static. */
    static String buildUserPrompt(AdminChatRequest request, List<RagDocumentRepository.RagHit> context) {
        StringBuilder sb = new StringBuilder("Yönetici sorusu: ").append(request.message()).append("\n\n");

        if (context.isEmpty()) {
            sb.append("SEMANTİK BAĞLAM: Bu soru için vektör deposunda benzer doküman bulunamadı.\n");
        } else {
            sb.append("SEMANTİK BAĞLAM (benzerlik en yüksekten başlayarak):\n");
            int i = 1;
            for (RagDocumentRepository.RagHit hit : context) {
                Map<String, Object> metadata = hit.metadata();
                sb.append("\n[BÖLÜM ").append(i++)
                        .append(" | kaynak=").append(hit.sourceType())
                        .append(" | sınıf=").append(metadata.getOrDefault("classroomName", "-"))
                        .append(" | ders=").append(metadata.getOrDefault("subjectName", "-"));

                if (metadata.get("examTitle") != null) {
                    sb.append(" | deneme=").append(metadata.get("examTitle"));
                }
                if (metadata.get("observedAt") != null) {
                    sb.append(" | gözlemTarihi=").append(metadata.get("observedAt"));
                }
                sb.append(" | benzerlik=")
                        .append(String.format(java.util.Locale.ROOT, "%.2f", hit.similarity()));
                sb.append("]\n").append(hit.content()).append("\n");
            }
        }
        return sb.toString();
    }
}
