package com.learniq.ai.chat;

import com.learniq.ai.chat.ChatEntityResolver.Named;
import com.learniq.ai.chat.ChatEntityResolver.Resolved;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ChatEntityResolver Unit Tests")
class ChatEntityResolverTest {

    private final Named c12a = new Named(UUID.randomUUID(), "12-A");
    private final Named c12b = new Named(UUID.randomUUID(), "12-B");
    private final Named mat = new Named(UUID.randomUUID(), "Matematik");
    private final Named fiz = new Named(UUID.randomUUID(), "Fizik");

    @Test
    @DisplayName("12-A sınıfı ve matematik dersi (çekimli) çözümlenir; tire/aksan farkı etkilemez")
    void resolvesClassroomAndSubject() {
        Resolved r = ChatEntityResolver.match(
                "12‑A sınıfının son denemedeki matematiğin net ortalaması nedir?",
                List.of(c12a, c12b), List.of(mat, fiz));

        assertThat(r.singleClassroomId()).isEqualTo(c12a.id());
        assertThat(r.singleSubjectId()).isEqualTo(mat.id());
    }

    @Test
    @DisplayName("Bitişik yazım (12a) ve büyük/küçük harf eşleşir")
    void resolvesCompactForm() {
        Resolved r = ChatEntityResolver.match("12a nasıl?", List.of(c12a, c12b), List.of());
        assertThat(r.singleClassroomId()).isEqualTo(c12a.id());
    }

    @Test
    @DisplayName("Birden fazla sınıf geçerse tekil kimlik null, liste dolu")
    void multipleClassrooms() {
        Resolved r = ChatEntityResolver.match("12-A ile 12-B karşılaştır", List.of(c12a, c12b), List.of());
        assertThat(r.singleClassroomId()).isNull();
        assertThat(r.classrooms()).hasSize(2);
    }

    @Test
    @DisplayName("Eşleşme yoksa boş sonuç")
    void noMatch() {
        Resolved r = ChatEntityResolver.match("Genel durum nedir?", List.of(c12a), List.of(mat));
        assertThat(r.isEmpty()).isTrue();
    }

    @Test
    @DisplayName("112-A gibi benzer ifade 12-A ile karışmaz")
    void noFalsePositive() {
        Resolved r = ChatEntityResolver.match("112-A sınıfı", List.of(c12a), List.of());
        assertThat(r.classrooms()).isEmpty();
    }

    @Test
    @DisplayName("Türkçe iyelik ekli öğrenci adı (Emre Yıldırım'ın) ve aksansız yazım deterministik eşleşir")
    void resolvesTurkishStudentNames() {
        Named emre = new Named(UUID.randomUUID(), "Emre Yıldırım");
        Named arda = new Named(UUID.randomUUID(), "Arda Şen");

        Resolved r = ChatEntityResolver.match(
                "Emre Yıldırım'ın 2026 TYT Deneme 2 sınavındaki netleri kaçtır?",
                List.of(c12a, c12b), List.of(mat, fiz), List.of(emre, arda));
        assertThat(r.students()).containsExactly(emre);

        List<Named> asciiMatch = ChatEntityResolver.matchStudents("emre yildirim", List.of(emre, arda), true);
        assertThat(asciiMatch).containsExactly(emre);

        List<Named> partialMatch = ChatEntityResolver.matchStudents("Arda", List.of(emre, arda), true);
        assertThat(partialMatch).containsExactly(arda);
    }
}
