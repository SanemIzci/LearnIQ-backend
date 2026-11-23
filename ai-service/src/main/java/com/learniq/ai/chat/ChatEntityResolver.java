package com.learniq.ai.chat;

import com.learniq.common.tenant.TenantSchemaValidator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Kullanıcı mesajındaki sınıf ("12-A") ve ders ("matematik") adlarını LLM'den ÖNCE,
 * deterministik olarak kiracı şemasındaki kayıtlarla eşleştirir.
 *
 * Amaç: LLM'den ad → UUID çevirisi beklememek. Çözümlenen kimlikler retrieval
 * filtresine ve araç çağrılarına sunucu tarafında varsayılan olarak uygulanır.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatEntityResolver {

    private static final int MAX_WINDOW = 4;
    private static final int MIN_STEM_TOKEN_LENGTH = 5;

    private final JdbcTemplate jdbcTemplate;

    public record Named(UUID id, String name) {}

    public record Resolved(List<Named> classrooms, List<Named> subjects) {
        public static Resolved empty() {
            return new Resolved(List.of(), List.of());
        }

        /** Mesajda tek bir sınıf geçiyorsa kimliği, aksi halde null. */
        public UUID singleClassroomId() {
            return classrooms.size() == 1 ? classrooms.get(0).id() : null;
        }

        /** Mesajda tek bir ders geçiyorsa kimliği, aksi halde null. */
        public UUID singleSubjectId() {
            return subjects.size() == 1 ? subjects.get(0).id() : null;
        }

        public boolean isEmpty() {
            return classrooms.isEmpty() && subjects.isEmpty();
        }
    }

    /** Çözümleme başarısız olursa boş sonuç döner; chat çözümlemesiz devam eder. */
    public Resolved resolve(String tenantSchema, String message) {
        if (message == null || message.isBlank()) {
            return Resolved.empty();
        }
        try {
            String schema = TenantSchemaValidator.requireValid(tenantSchema);
            List<Named> classrooms = load(schema, "classrooms");
            List<Named> subjects = load(schema, "subjects");
            return match(message, classrooms, subjects);
        } catch (RuntimeException e) {
            log.warn("Sınıf/ders çözümleme atlandı: {}", e.getMessage());
            return Resolved.empty();
        }
    }

    private List<Named> load(String schema, String table) {
        return jdbcTemplate.query(
                "SELECT id, name FROM " + schema + "." + table,
                (rs, rowNum) -> new Named(UUID.fromString(rs.getString("id")), rs.getString("name")));
    }

    /** Saf eşleştirme mantığı (DB'siz test edilebilir). */
    static Resolved match(String message, List<Named> classrooms, List<Named> subjects) {
        List<String> tokens = tokens(message);

        List<Named> matchedClassrooms = new ArrayList<>();
        for (Named c : classrooms) {
            if (c.name() != null && containsPhrase(tokens, compact(c.name()))) {
                matchedClassrooms.add(c);
            }
        }

        List<Named> exact = new ArrayList<>();
        List<Named> stem = new ArrayList<>();
        for (Named s : subjects) {
            if (s.name() == null) continue;
            if (containsPhrase(tokens, compact(s.name()))) {
                exact.add(s);
            } else if (stemMatches(tokens, s.name())) {
                stem.add(s);
            }
        }
        List<Named> matchedSubjects = exact.isEmpty() ? stem : exact;
        return new Resolved(List.copyOf(matchedClassrooms), List.copyOf(matchedSubjects));
    }

    /** Ardışık en çok MAX_WINDOW token'ın birleşimi aranan ifadeye eşit mi ("12","a" → "12a"). */
    private static boolean containsPhrase(List<String> tokens, String compactName) {
        if (compactName.isEmpty()) return false;
        for (int i = 0; i < tokens.size(); i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = i; j < Math.min(tokens.size(), i + MAX_WINDOW); j++) {
                sb.append(tokens.get(j));
                if (sb.length() > compactName.length()) break;
                if (sb.toString().equals(compactName)) return true;
            }
        }
        return false;
    }

    /** "TYT Matematik" için mesajdaki "matematiğin/matematik" gibi çekimli biçimleri yakalar. */
    private static boolean stemMatches(List<String> messageTokens, String subjectName) {
        for (String subjectToken : tokens(subjectName)) {
            if (subjectToken.length() < MIN_STEM_TOKEN_LENGTH) continue;
            String stem = subjectToken.substring(0, subjectToken.length() - 1);
            for (String t : messageTokens) {
                if (t.startsWith(stem)) return true;
            }
        }
        return false;
    }

    private static String compact(String s) {
        return String.join("", tokens(s));
    }

    /** Türkçe duyarlı küçültme + aksan sadeleştirme + alfanümerik olmayanlardan bölme. */
    static List<String> tokens(String s) {
        String lower = s.toLowerCase(new Locale("tr", "TR"));
        String folded = Normalizer.normalize(lower, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "")
                .replace('ı', 'i');
        List<String> out = new ArrayList<>();
        for (String t : folded.split("[^\\p{L}\\p{Nd}]+")) {
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }
}

