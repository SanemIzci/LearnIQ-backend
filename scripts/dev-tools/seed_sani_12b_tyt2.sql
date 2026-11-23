-- =================================================================================
-- SEED: 12-B SINIFI + 2026 TYT DENEME 2 (9 BRANŞLI YENİ DERS YAPISI)
-- Target Tenant: sani_egitim
-- =================================================================================
-- İçerik:
--   1. Yeni 9 branşlı TYT dersleri & exam_type_subject_rules (toplam 120 soru, 4 yanlış 1 doğru)
--   2. 12-B sınıfı + 10 mock öğrenci (şifre: Admin@1234) + branş öğretmen atamaları
--   3. "2026 TYT Deneme 2" sınavı (FINALIZED) — hem 12-A hem 12-B atanır
--   4. 12-B (10 öğrenci) ve 12-A (mevcut 10 öğrenci) için 9 branşta gerçekçi mock sonuçlar
--   5. class_subject_trends agregasyonu (12-A için Deneme 1→2 delta/trend dahil)
--   6. 12-B için 3 adet pedagojik öğretmen gözlem notu (RAG semantik bağlamı)
--
-- Çalıştırma:
--   docker exec -i learniq-postgres psql -U learniq_admin -d learniq_db < scripts/dev-tools/seed_sani_12b_tyt2.sql
-- Ardından RAG vektör indeksleme (backfill):
--   curl -X POST "http://localhost:8084/api/v1/admin/ai/rag/backfill?batchSize=100" -H "X-Tenant-Id: sani_egitim" -H "X-User-Role: ADMIN"
-- =================================================================================

SET search_path TO sani_egitim, public;

DO $$
DECLARE
    v_exam2_id      UUID := 'bb1914b0-4ffd-4712-98e9-fd4100816e42';
    v_exam1_id      UUID;
    v_class_12a     UUID;
    v_class_12b     UUID;
    v_admin_id      UUID;
    v_pw_hash       VARCHAR(255);

    -- 9 Branş ID'leri
    v_sub_tur       UUID;
    v_sub_mat       UUID;
    v_sub_fiz       UUID;
    v_sub_kim       UUID;
    v_sub_biy       UUID;
    v_sub_tar       UUID;
    v_sub_cog       UUID;
    v_sub_fel       UUID;
    v_sub_din       UUID;

    -- Öğretmenler
    v_t_mat         UUID;
    v_t_tur         UUID;
    v_t_fiz         UUID;
    v_t_tar         UUID;

    -- Döngü değişkenleri
    r_stu           RECORD;
    v_idx           INT;
    v_c             INT;
    v_w             INT;
    v_net           DECIMAL(5,2);
    v_prev_net      DECIMAL(5,2);
    v_delta         DECIMAL(5,2);
    v_dir           VARCHAR(10);
    r_trend         RECORD;
BEGIN
    -- 0. Mevcut referansları bul
    SELECT id INTO v_class_12a FROM classrooms WHERE name ILIKE '12-A' OR name ILIKE '12‑A' LIMIT 1;
    SELECT id INTO v_exam1_id  FROM exams WHERE id <> v_exam2_id ORDER BY exam_date ASC LIMIT 1;
    SELECT id INTO v_admin_id  FROM users WHERE role = 'ADMIN' LIMIT 1;
    SELECT password_hash INTO v_pw_hash FROM users WHERE username = 'ali_yilmaz' LIMIT 1;
    IF v_pw_hash IS NULL THEN
        SELECT password_hash INTO v_pw_hash FROM users LIMIT 1;
    END IF;

    IF v_class_12a IS NULL THEN
        RAISE EXCEPTION 'sani_egitim şemasında 12-A sınıfı bulunamadı!';
    END IF;

    -- 1. 9 Branşı doğrula / eksikse ekle (kullanıcının yeni tanımladığı isimlerle)
    INSERT INTO subjects (name) VALUES
        ('Türkçe'), ('Matematik'),
        ('TYT Fizik'), ('TYT Kimya'), ('TYT Biyoloji'),
        ('TYT Tarih'), ('TYT Coğrafya'), ('TYT Felsefe'), ('TYT Din')
    ON CONFLICT (name) DO NOTHING;

    SELECT id INTO v_sub_tur FROM subjects WHERE name = 'Türkçe' LIMIT 1;
    SELECT id INTO v_sub_mat FROM subjects WHERE name = 'Matematik' LIMIT 1;
    SELECT id INTO v_sub_fiz FROM subjects WHERE name = 'TYT Fizik' LIMIT 1;
    SELECT id INTO v_sub_kim FROM subjects WHERE name = 'TYT Kimya' LIMIT 1;
    SELECT id INTO v_sub_biy FROM subjects WHERE name = 'TYT Biyoloji' LIMIT 1;
    SELECT id INTO v_sub_tar FROM subjects WHERE name = 'TYT Tarih' LIMIT 1;
    SELECT id INTO v_sub_cog FROM subjects WHERE name = 'TYT Coğrafya' LIMIT 1;
    SELECT id INTO v_sub_fel FROM subjects WHERE name = 'TYT Felsefe' LIMIT 1;
    SELECT id INTO v_sub_din FROM subjects WHERE name = 'TYT Din' LIMIT 1;

    -- TYT soru sayısı kuralları (toplam 120 soru, 4 yanlış 1 doğru)
    INSERT INTO exam_type_subject_rules (exam_type, subject_id, question_count, penalty_divisor) VALUES
        ('TYT', v_sub_tur, 40, 4.0),
        ('TYT', v_sub_mat, 40, 4.0),
        ('TYT', v_sub_fiz,  7, 4.0),
        ('TYT', v_sub_kim,  7, 4.0),
        ('TYT', v_sub_biy,  6, 4.0),
        ('TYT', v_sub_tar,  5, 4.0),
        ('TYT', v_sub_cog,  5, 4.0),
        ('TYT', v_sub_fel,  5, 4.0),
        ('TYT', v_sub_din,  5, 4.0)
    ON CONFLICT (exam_type, subject_id) DO NOTHING;

    -- 2. 12-B Sınıfını oluştur (varsa mevcut ID'yi kullan)
    SELECT id INTO v_class_12b FROM classrooms WHERE name = '12-B' LIMIT 1;
    IF v_class_12b IS NULL THEN
        v_class_12b := '34846d3e-90fd-4921-ad12-9e707fbf79bf'::UUID;
        INSERT INTO classrooms (id, name) VALUES (v_class_12b, '12-B')
        ON CONFLICT (id) DO NOTHING;
    END IF;

    -- Mevcut tüm branş öğretmenlerini 12-B sınıfına da ata
    INSERT INTO classroom_teachers (classroom_id, teacher_id)
    SELECT v_class_12b, id FROM users WHERE role = 'TEACHER'
    ON CONFLICT DO NOTHING;

    -- 3. 12-B için 10 Mock Öğrenci oluştur (şifre: Admin@1234)
    INSERT INTO users (id, username, password_hash, email, full_name, role, active) VALUES
        ('b1000000-0000-0000-0000-000000000001', 'emre_yildirim', v_pw_hash, 'emre@sani.k12.tr',   'Emre Yıldırım',  'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000002', 'selin_kaya',    v_pw_hash, 'selin@sani.k12.tr',  'Selin Kaya',     'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000003', 'mert_aksoy',    v_pw_hash, 'mert@sani.k12.tr',   'Mert Aksoy',     'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000004', 'zeynep_karahan',v_pw_hash, 'zeynepk@sani.k12.tr','Zeynep Karahan', 'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000005', 'yusuf_polat',   v_pw_hash, 'yusuf@sani.k12.tr',  'Yusuf Polat',    'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000006', 'irem_ozdemir',  v_pw_hash, 'irem@sani.k12.tr',   'İrem Özdemir',   'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000007', 'kaan_bozkurt',  v_pw_hash, 'kaan@sani.k12.tr',   'Kaan Bozkurt',   'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000008', 'defne_kurt',    v_pw_hash, 'defne@sani.k12.tr',  'Defne Kurt',     'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000009', 'arda_sen',      v_pw_hash, 'arda@sani.k12.tr',   'Arda Şen',       'STUDENT', TRUE),
        ('b1000000-0000-0000-0000-000000000010', 'eylul_cetin',   v_pw_hash, 'eylul@sani.k12.tr',  'Eylül Çetin',    'STUDENT', TRUE)
    ON CONFLICT (username) DO NOTHING;

    INSERT INTO classroom_students (classroom_id, student_id)
    SELECT v_class_12b, id FROM users
     WHERE username IN ('emre_yildirim','selin_kaya','mert_aksoy','zeynep_karahan','yusuf_polat',
                        'irem_ozdemir','kaan_bozkurt','defne_kurt','arda_sen','eylul_cetin')
    ON CONFLICT (student_id) DO NOTHING;

    -- 4. Yeni Sınav: "2026 TYT Deneme 2" (FINALIZED, 9 branşlı)
    INSERT INTO exams (id, title, exam_date, exam_type, status, created_by, finalized_at)
    VALUES (v_exam2_id, '2026 TYT Deneme 2', DATE '2026-11-20', 'TYT', 'FINALIZED', v_admin_id, NOW())
    ON CONFLICT (id) DO UPDATE SET title = EXCLUDED.title, exam_date = EXCLUDED.exam_date, status = 'FINALIZED';

    INSERT INTO exam_classrooms (exam_id, classroom_id) VALUES
        (v_exam2_id, v_class_12a),
        (v_exam2_id, v_class_12b)
    ON CONFLICT DO NOTHING;

    INSERT INTO exam_subjects (exam_id, subject_id) VALUES
        (v_exam2_id, v_sub_tur),
        (v_exam2_id, v_sub_mat),
        (v_exam2_id, v_sub_fiz),
        (v_exam2_id, v_sub_kim),
        (v_exam2_id, v_sub_biy),
        (v_exam2_id, v_sub_tar),
        (v_exam2_id, v_sub_cog),
        (v_exam2_id, v_sub_fel),
        (v_exam2_id, v_sub_din)
    ON CONFLICT DO NOTHING;

    -- 5A. 12-B Sınıfı Mock Netleri (Sayısal/Fen güçlü, Tarih/Felsefe/Türkçe daha zayıf; 9. ve 10. öğrenciler risk grubunda)
    --     (idx 1..10: güçlüden zayıfa doğru kademeli profil)
    v_idx := 0;
    FOR r_stu IN
        SELECT u.id AS student_id
          FROM classroom_students cs
          JOIN users u ON u.id = cs.student_id
         WHERE cs.classroom_id = v_class_12b
         ORDER BY u.id
    LOOP
        v_idx := v_idx + 1;

        -- Türkçe (40): ~25.5 net ort (%63.8) — 12-A'nın gerisinde
        v_c := (ARRAY[33,31,30,28,27,26,25,24,18,16])[v_idx];
        v_w := (ARRAY[ 4, 4, 4, 4, 4, 4, 4, 4, 8, 8])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_tur, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- Matematik (40): ~30.5 net ort (%76.3) — 12-B'nin güçlü alanı
        v_c := (ARRAY[38,37,35,34,33,31,29,28,20,18])[v_idx];
        v_w := (ARRAY[ 2, 2, 2, 4, 4, 4, 4, 4, 8, 8])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_mat, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Fizik (7): ~5.80 net ort (%82.9) — 12-B'nin EN GÜÇLÜ dersi!
        v_c := (ARRAY[ 7, 7, 6, 6, 6, 6, 6, 5, 4, 4])[v_idx];
        v_w := (ARRAY[ 0, 0, 1, 1, 1, 1, 1, 1, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_fiz, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Kimya (7): ~5.45 net ort (%77.9)
        v_c := (ARRAY[ 7, 6, 6, 6, 6, 5, 5, 5, 4, 4])[v_idx];
        v_w := (ARRAY[ 0, 1, 1, 1, 1, 1, 2, 2, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_kim, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Biyoloji (6): ~4.45 net ort (%74.2)
        v_c := (ARRAY[ 6, 5, 5, 5, 5, 4, 4, 4, 3, 3])[v_idx];
        v_w := (ARRAY[ 0, 1, 1, 1, 1, 1, 1, 2, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_biy, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Tarih (5): ~2.45 net ort (%49.0) — 12-B'nin EN ZAYIF dersi!
        v_c := (ARRAY[ 4, 3, 3, 3, 3, 3, 2, 2, 2, 1])[v_idx];
        v_w := (ARRAY[ 1, 2, 2, 2, 2, 2, 2, 2, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_tar, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Coğrafya (5): ~3.10 net ort (%62.0)
        v_c := (ARRAY[ 4, 4, 4, 3, 3, 3, 3, 3, 2, 2])[v_idx];
        v_w := (ARRAY[ 1, 1, 1, 1, 1, 1, 1, 2, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_cog, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Felsefe (5): ~2.80 net ort (%56.0)
        v_c := (ARRAY[ 4, 4, 3, 3, 3, 3, 3, 2, 2, 2])[v_idx];
        v_w := (ARRAY[ 1, 1, 1, 2, 2, 2, 2, 2, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_fel, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Din (5): ~3.75 net ort (%75.0)
        v_c := (ARRAY[ 5, 4, 4, 4, 4, 4, 4, 3, 3, 3])[v_idx];
        v_w := (ARRAY[ 0, 1, 1, 1, 1, 1, 1, 1, 1, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_din, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;
    END LOOP;

    -- 5B. 12-A Sınıfı için de 2026 TYT Deneme 2 sonuçları (Sınavlar arası trend + 12-A vs 12-B karşılaştırması için)
    --     Türkçe UP (~31.3 net, Deneme 1: 28.88), Matematik DOWN (~23.8 net, Deneme 1: 26.05),
    --     Sosyal branşları güçlü (Tarih %78, Coğrafya %76), Fizik daha zayıf (%54).
    v_idx := 0;
    FOR r_stu IN
        SELECT u.id AS student_id
          FROM classroom_students cs
          JOIN users u ON u.id = cs.student_id
         WHERE cs.classroom_id = v_class_12a
         ORDER BY u.id
    LOOP
        v_idx := v_idx + 1;
        IF v_idx > 10 THEN EXIT; END IF;

        -- Türkçe (40): ~31.30 net (%78.3) → Deneme 1'e (28.88) göre UP!
        v_c := (ARRAY[37,36,35,34,33,32,31,30,27,25])[v_idx];
        v_w := (ARRAY[ 2, 2, 2, 4, 4, 4, 4, 4, 4, 4])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_tur, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- Matematik (40): ~23.80 net (%59.5) → Deneme 1'e (26.05) göre DOWN!
        v_c := (ARRAY[31,30,29,27,26,25,24,23,19,16])[v_idx];
        v_w := (ARRAY[ 4, 4, 4, 4, 4, 4, 4, 4, 8, 8])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_mat, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Fizik (7): ~3.80 net (%54.3) — 12-A'nın en zayıf dersi
        v_c := (ARRAY[ 5, 5, 5, 4, 4, 4, 4, 4, 3, 2])[v_idx];
        v_w := (ARRAY[ 1, 1, 1, 1, 2, 2, 2, 2, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_fiz, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Kimya (7): ~4.55 net (%65.0)
        v_c := (ARRAY[ 6, 5, 5, 5, 5, 5, 4, 4, 4, 3])[v_idx];
        v_w := (ARRAY[ 1, 1, 1, 1, 1, 1, 1, 2, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_kim, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Biyoloji (6): ~4.10 net (%68.3)
        v_c := (ARRAY[ 5, 5, 5, 4, 4, 4, 4, 4, 3, 3])[v_idx];
        v_w := (ARRAY[ 0, 1, 1, 1, 1, 1, 1, 1, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_biy, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Tarih (5): ~3.95 net (%79.0) — 12-A'nın EN GÜÇLÜ dersi!
        v_c := (ARRAY[ 5, 5, 4, 4, 4, 4, 4, 4, 3, 3])[v_idx];
        v_w := (ARRAY[ 0, 0, 1, 1, 1, 1, 1, 1, 1, 1])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_tar, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Coğrafya (5): ~3.75 net (%75.0)
        v_c := (ARRAY[ 5, 4, 4, 4, 4, 4, 4, 3, 3, 3])[v_idx];
        v_w := (ARRAY[ 0, 1, 1, 1, 1, 1, 1, 1, 1, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_cog, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Felsefe (5): ~3.60 net (%72.0)
        v_c := (ARRAY[ 4, 4, 4, 4, 4, 4, 3, 3, 3, 3])[v_idx];
        v_w := (ARRAY[ 0, 0, 1, 1, 1, 1, 1, 1, 2, 2])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_fel, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;

        -- TYT Din (5): ~3.85 net (%77.0)
        v_c := (ARRAY[ 5, 4, 4, 4, 4, 4, 4, 4, 3, 3])[v_idx];
        v_w := (ARRAY[ 0, 0, 1, 1, 1, 1, 1, 1, 1, 1])[v_idx];
        INSERT INTO student_subject_results (student_id, exam_id, subject_id, correct_count, wrong_count, net_score)
        VALUES (r_stu.student_id, v_exam2_id, v_sub_din, v_c, v_w, v_c - (v_w / 4.0))
        ON CONFLICT (student_id, exam_id, subject_id) DO UPDATE SET correct_count=EXCLUDED.correct_count, wrong_count=EXCLUDED.wrong_count, net_score=EXCLUDED.net_score;
    END LOOP;

    -- 6. student_exam_results (toplam net, sınıf sırası, okul sırası, yüzdelik dilim, APPROVED)
    WITH totals AS (
        SELECT ssr.student_id,
               cs.classroom_id,
               SUM(ssr.net_score) AS total_net
          FROM student_subject_results ssr
          JOIN classroom_students cs ON cs.student_id = ssr.student_id
         WHERE ssr.exam_id = v_exam2_id
         GROUP BY ssr.student_id, cs.classroom_id
    ),
    ranked AS (
        SELECT student_id,
               total_net,
               RANK() OVER (PARTITION BY classroom_id ORDER BY total_net DESC) AS c_rank,
               RANK() OVER (ORDER BY total_net DESC) AS s_rank,
               ROUND((PERCENT_RANK() OVER (ORDER BY total_net DESC) * 100.0)::numeric, 2) AS pct
          FROM totals
    )
    INSERT INTO student_exam_results (student_id, exam_id, total_score, class_rank, school_rank, percentile, status, entry_method, reviewed_by, reviewed_at)
    SELECT student_id, v_exam2_id, total_net, c_rank, s_rank, pct, 'APPROVED', 'TEACHER_BULK', v_admin_id, NOW()
      FROM ranked
    ON CONFLICT (student_id, exam_id) DO UPDATE SET
        total_score  = EXCLUDED.total_score,
        class_rank   = EXCLUDED.class_rank,
        school_rank  = EXCLUDED.school_rank,
        percentile   = EXCLUDED.percentile,
        status       = 'APPROVED';

    -- 7. class_subject_trends hesapla (hem 12-A hem 12-B için, 9 branşın tamamında; 12-A için önceki denemeye göre delta & UP/DOWN/STABLE)
    FOR r_trend IN
        SELECT cs.classroom_id,
               ssr.subject_id,
               ROUND(AVG(ssr.net_score), 2) AS avg_net,
               ROUND(AVG(ser.total_score), 2) AS avg_score,
               COUNT(*) AS student_count,
               (SELECT COUNT(*) FROM classroom_students cs2 WHERE cs2.classroom_id = cs.classroom_id) AS expected_count
          FROM student_subject_results ssr
          JOIN classroom_students cs ON cs.student_id = ssr.student_id
          JOIN student_exam_results ser ON ser.student_id = ssr.student_id AND ser.exam_id = ssr.exam_id
         WHERE ssr.exam_id = v_exam2_id
         GROUP BY cs.classroom_id, ssr.subject_id
    LOOP
        v_prev_net := NULL;
        IF v_exam1_id IS NOT NULL THEN
            SELECT avg_net INTO v_prev_net
              FROM class_subject_trends
             WHERE classroom_id = r_trend.classroom_id
               AND subject_id   = r_trend.subject_id
               AND exam_id      = v_exam1_id
             LIMIT 1;
        END IF;

        IF v_prev_net IS NOT NULL THEN
            v_delta := r_trend.avg_net - v_prev_net;
            IF v_delta >= 0.50 THEN
                v_dir := 'UP';
            ELSIF v_delta <= -0.50 THEN
                v_dir := 'DOWN';
            ELSE
                v_dir := 'STABLE';
            END IF;
        ELSE
            v_delta := NULL;
            v_dir := 'STABLE';
        END IF;

        INSERT INTO class_subject_trends
            (classroom_id, subject_id, exam_id, avg_net, avg_score, student_count, expected_student_count,
             participation_rate, delta_from_previous, trend_direction, calculated_at, calc_version)
        VALUES
            (r_trend.classroom_id, r_trend.subject_id, v_exam2_id, r_trend.avg_net, r_trend.avg_score,
             r_trend.student_count, r_trend.expected_count,
             ROUND((r_trend.student_count::numeric / NULLIF(r_trend.expected_count, 0)) * 100.0, 2),
             v_delta, v_dir, NOW(), 1)
        ON CONFLICT (classroom_id, subject_id, exam_id) DO UPDATE SET
            avg_net                = EXCLUDED.avg_net,
            avg_score              = EXCLUDED.avg_score,
            student_count          = EXCLUDED.student_count,
            expected_student_count = EXCLUDED.expected_student_count,
            participation_rate     = EXCLUDED.participation_rate,
            delta_from_previous    = EXCLUDED.delta_from_previous,
            trend_direction        = EXCLUDED.trend_direction,
            calculated_at          = NOW(),
            calc_version           = class_subject_trends.calc_version + 1;
    END LOOP;

    -- 8. 12-B için 3 adet pedagojik öğretmen gözlem notu (RAG karşılaştırmalı soruları için)
    SELECT id INTO v_t_mat FROM users WHERE username = 'ahmet_mat'   LIMIT 1;
    SELECT id INTO v_t_tur FROM users WHERE username = 'fatma_turkce' LIMIT 1;
    SELECT id INTO v_t_fiz FROM users WHERE username = 'mehmet_fizik' LIMIT 1;
    SELECT id INTO v_t_tar FROM users WHERE username = 'murat_tarih'  LIMIT 1;
    v_t_mat := COALESCE(v_t_mat, v_admin_id);
    v_t_tur := COALESCE(v_t_tur, v_t_mat);
    v_t_fiz := COALESCE(v_t_fiz, v_t_mat);
    v_t_tar := COALESCE(v_t_tar, v_t_mat);

    INSERT INTO teacher_observations (id, teacher_id, classroom_id, subject_id, exam_id, content, tags, version) VALUES
    (
        'eeeeeeee-0000-0000-0000-000000000011',
        v_t_fiz, v_class_12b, v_sub_fiz, v_exam2_id,
        '12-B sınıfı 2026 TYT Deneme 2 sınavında TYT Fizik ve Matematik branşlarında okulun en yüksek başarı oranına ulaştı. '
        || 'Özellikle Optik, Elektrik Devreleri ve Fonksiyonlar sorularında hız ve doğruluk çok yüksek. '
        || 'Bu başarının korunması için haftalık ileri düzey deneme kulübü önerildi.',
        '["guclu-alan", "tyt-fizik", "matematik"]'::jsonb,
        1
    ),
    (
        'eeeeeeee-0000-0000-0000-000000000012',
        v_t_tar, v_class_12b, v_sub_tar, v_exam2_id,
        '12-B sınıfında sözel/sosyal branşlarda ciddi eksiklik gözlemlendi: TYT Tarih (İnkılap Tarihi ve Osmanlı Kültür-Medeniyet) ile '
        || 'TYT Felsefe kavram sorularında yanlış sayısı çok yüksek. Öğrenciler sayısal derslere fazla odaklandığı için Sosyal Bilimler '
        || 'tekrarlarını ihmal ediyor. Salı günleri 1 saatlik TYT Tarih & Felsefe kavram özeti kampı planlandı.',
        '["zayif-konular", "tyt-tarih", "tyt-felsefe", "sosyal-eksikligi"]'::jsonb,
        1
    ),
    (
        'eeeeeeee-0000-0000-0000-000000000013',
        v_t_tur, v_class_12b, v_sub_tur, v_exam2_id,
        '12-B sınıfı Türkçe dersinde 12-A sınıfının gerisinde kaldı; özellikle uzun paragraf sorularında sabırsızlık ve '
        || 'erken şık işaretleme görülüyor. Risk altındaki öğrenciler Arda Şen ve Eylül Çetin ile birebir okuma-anlama etüdü başlatıldı.',
        '["turkce", "paragraf", "riskli-ogrenciler"]'::jsonb,
        1
    )
    ON CONFLICT (id) DO UPDATE SET
        content    = EXCLUDED.content,
        subject_id = EXCLUDED.subject_id,
        exam_id    = EXCLUDED.exam_id,
        version    = teacher_observations.version + 1;

    RAISE NOTICE '12-B sınıfı (10 öğrenci), 2026 TYT Deneme 2 (9 branş), 12-A & 12-B mock sonuçları, trendler ve 3 gözlem notu başarıyla oluşturuldu.';
END $$;

