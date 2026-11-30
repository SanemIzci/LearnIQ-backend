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

    public record Resolved(List<Named> classrooms, List<Named> subjects, List<Named> students) {
        public Resolved(List<Named> classrooms, List<Named> subjects) {
            this(classrooms, subjects, List.of());
        }

        public static Resolved empty() {
            return new Resolved(List.of(), List.of(), List.of());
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
            return classrooms.isEmpty() && subjects.isEmpty() && students.isEmpty();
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
            List<Named> students = loadStudents(schema);
            return match(message, classrooms, subjects, students);
        } catch (RuntimeException e) {
            log.warn("Sınıf/ders/öğrenci çözümleme atlandı: {}", e.getMessage());
            return Resolved.empty();
        }
    }

    /** Bir öğrenci adını veya UUID metnini deterministik olarak eşleşen öğrenci(ler)e çözer. */
    public List<Named> resolveStudents(String tenantSchema, String nameOrUuid) {
        if (nameOrUuid == null || nameOrUuid.isBlank()) {
            return List.of();
        }
        try {
            String schema = TenantSchemaValidator.requireValid(tenantSchema);
            List<Named> students = loadStudents(schema);
            UUID parsed = tryParseUuid(nameOrUuid);
            if (parsed != null) {
                return students.stream().filter(s -> parsed.equals(s.id())).toList();
            }
            return matchStudents(nameOrUuid, students, true);
        } catch (RuntimeException e) {
            log.warn("Öğrenci adı çözümlenemedi ({}): {}", nameOrUuid, e.getMessage());
            return List.of();
        }
    }

    /** Bir sınav başlığını veya UUID metnini deterministik olarak exam UUID'sine çözer. */
    public UUID resolveExamId(String tenantSchema, String titleOrUuid) {
        UUID parsed = tryParseUuid(titleOrUuid);
        if (parsed != null) {
            return parsed;
        }
        if (titleOrUuid == null || titleOrUuid.isBlank()) {
            return null;
        }
        try {
            String schema = TenantSchemaValidator.requireValid(tenantSchema);
            List<Named> exams = jdbcTemplate.query(
                    "SELECT id, title FROM " + schema + ".exams ORDER BY exam_date DESC, id DESC",
                    (rs, rowNum) -> new Named(UUID.fromString(rs.getString("id")), rs.getString("title")));
            List<String> queryTokens = tokens(titleOrUuid);
            for (Named exam : exams) {
                if (exam.name() != null && containsPhrase(queryTokens, compact(exam.name()))) {
                    return exam.id();
                }
            }
            String compactQuery = compact(titleOrUuid);
            if (compactQuery.length() >= 4) {
                for (Named exam : exams) {
                    if (exam.name() != null && containsPhrase(tokens(exam.name()), compactQuery)) {
                        return exam.id();
                    }
                }
            }
            return null;
        } catch (RuntimeException e) {
            log.warn("Sınav başlığı çözümlenemedi ({}): {}", titleOrUuid, e.getMessage());
            return null;
        }
    }

    /** Tek bir sınıf adını veya UUID metnini deterministik olarak classroom UUID'sine çözer. */
    public UUID resolveClassroomId(String tenantSchema, String nameOrUuid) {
        UUID parsed = tryParseUuid(nameOrUuid);
        if (parsed != null) {
            return parsed;
        }
        if (nameOrUuid == null || nameOrUuid.isBlank()) {
            return null;
        }
        try {
            String schema = TenantSchemaValidator.requireValid(tenantSchema);
            Resolved matched = match(nameOrUuid, load(schema, "classrooms"), List.of());
            return matched.classrooms().isEmpty() ? null : matched.classrooms().get(0).id();
        } catch (RuntimeException e) {
            log.warn("Sınıf adı çözümlenemedi ({}): {}", nameOrUuid, e.getMessage());
            return null;
        }
    }

    /** Tek bir ders adını veya UUID metnini deterministik olarak subject UUID'sine çözer. */
    public UUID resolveSubjectId(String tenantSchema, String nameOrUuid) {
        UUID parsed = tryParseUuid(nameOrUuid);
        if (parsed != null) {
            return parsed;
        }
        if (nameOrUuid == null || nameOrUuid.isBlank()) {
            return null;
        }
        try {
            String schema = TenantSchemaValidator.requireValid(tenantSchema);
            Resolved matched = match(nameOrUuid, List.of(), load(schema, "subjects"));
            return matched.subjects().isEmpty() ? null : matched.subjects().get(0).id();
        } catch (RuntimeException e) {
            log.warn("Ders adı çözümlenemedi ({}): {}", nameOrUuid, e.getMessage());
            return null;
        }
    }

    /** Sınıf kimliğinin doğal adını (ör. "12-A") döndürür. */
    public String resolveClassroomName(String tenantSchema, UUID classroomId) {
        return querySingleLabel(tenantSchema, classroomId, "classrooms", "name", "Sınıf adı");
    }

    /** Ders kimliğinin doğal adını (ör. "Matematik") döndürür. */
    public String resolveSubjectName(String tenantSchema, UUID subjectId) {
        return querySingleLabel(tenantSchema, subjectId, "subjects", "name", "Ders adı");
    }

    /** Sınav kimliğinin başlığını döndürür. */
    public String resolveExamTitle(String tenantSchema, UUID examId) {
        return querySingleLabel(tenantSchema, examId, "exams", "title", "Sınav başlığı");
    }

    /** Bir öğrencinin kayıtlı olduğu sınıfı (id + ad) döndürür; yoksa null. */
    public Named resolveStudentClassroom(String tenantSchema, UUID studentId) {
        if (studentId == null) {
            return null;
        }
        try {
            String schema = TenantSchemaValidator.requireValid(tenantSchema);
            List<Named> rows = jdbcTemplate.query(
                    "SELECT c.id, c.name FROM " + schema + ".classroom_students cs "
                            + "JOIN " + schema + ".classrooms c ON c.id = cs.classroom_id "
                            + "WHERE cs.student_id = ? LIMIT 1",
                    (rs, rowNum) -> new Named(UUID.fromString(rs.getString("id")), rs.getString("name")),
                    studentId);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (RuntimeException e) {
            log.warn("Öğrenci sınıfı çözümlenemedi ({}): {}", studentId, e.getMessage());
            return null;
        }
    }

    private String querySingleLabel(String tenantSchema, UUID id, String table, String column, String logLabel) {
        if (id == null) {
            return null;
        }
        try {
            String schema = TenantSchemaValidator.requireValid(tenantSchema);
            List<String> rows = jdbcTemplate.query(
                    "SELECT " + column + " FROM " + schema + "." + table + " WHERE id = ? LIMIT 1",
                    (rs, rowNum) -> rs.getString(column),
                    id);
            return rows.isEmpty() ? null : rows.get(0);
        } catch (RuntimeException e) {
            log.warn("{} çözümlenemedi ({}): {}", logLabel, id, e.getMessage());
            return null;
        }
    }

    private static UUID tryParseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private List<Named> load(String schema, String table) {
        return jdbcTemplate.query(
                "SELECT id, name FROM " + schema + "." + table,
                (rs, rowNum) -> new Named(UUID.fromString(rs.getString("id")), rs.getString("name")));
    }

    private List<Named> loadStudents(String schema) {
        return jdbcTemplate.query(
                "SELECT id, full_name FROM " + schema + ".users WHERE role = 'STUDENT' AND active = TRUE",
                (rs, rowNum) -> new Named(UUID.fromString(rs.getString("id")), rs.getString("full_name")));
    }

    /** Saf eşleştirme mantığı (DB'siz test edilebilir). */
    static Resolved match(String message, List<Named> classrooms, List<Named> subjects) {
        return match(message, classrooms, subjects, List.of());
    }

    static Resolved match(String message, List<Named> classrooms, List<Named> subjects, List<Named> students) {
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
        List<Named> matchedStudents = matchStudents(message, students, false);
        return new Resolved(List.copyOf(matchedClassrooms), List.copyOf(matchedSubjects), List.copyOf(matchedStudents));
    }

    /**
     * Mesajda veya doğrudan öğrenci adı sorgusunda geçen öğrencileri Türkçe duyarlı eşleştirir.
     * Türkçe iyelik/hal ekleri ("Emre Yıldırım'ın" → ["emre","yildirim","in"]) token bölmesiyle
     * otomatik ayrıldığı için containsPhrase tam adı güvenle yakalar.
     */
    static List<Named> matchStudents(String text, List<Named> students, boolean allowPartialQuery) {
        if (text == null || text.isBlank() || students == null || students.isEmpty()) {
            return List.of();
        }
        List<String> textTokens = tokens(text);
        List<Named> exact = new ArrayList<>();
        for (Named st : students) {
            if (st.name() == null || st.name().isBlank()) continue;
            if (containsPhrase(textTokens, compact(st.name()))) {
                exact.add(st);
            }
        }
        if (!exact.isEmpty() || !allowPartialQuery) {
            return exact;
        }
        // Doğrudan tool parametresinde yalnızca ad veya soyad verildiyse (ör. "Emre") yedek eşleşme
        String compactQuery = compact(text);
        if (compactQuery.length() < 3) {
            return List.of();
        }
        List<Named> partial = new ArrayList<>();
        for (Named st : students) {
            if (st.name() == null || st.name().isBlank()) continue;
            if (containsPhrase(tokens(st.name()), compactQuery)) {
                partial.add(st);
            }
        }
        return partial;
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

