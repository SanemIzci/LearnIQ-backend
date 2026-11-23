-- =================================================================================
-- SEED RAG TEST SCENARIOS (TEACHER OBSERVATIONS) FOR TENANT: sani_egitim
-- =================================================================================
-- Amaç: 12-A sınıfı için branş bazlı zayıf konular, kazanım eksikleri,
--       öğrenci gözlemleri ve aksiyon planlarını teacher_observations tablosuna ekler.
-- Çalıştırma:
--   docker exec -i learniq-postgres psql -U learniq_admin -d learniq_db < scripts/dev-tools/seed_sani_rag_scenarios.sql
-- Ardından vektör indeksleme (backfill):
--   curl -X POST "http://localhost:8084/api/v1/admin/ai/rag/backfill?batchSize=50" -H "X-Tenant-Id: sani_egitim" -H "X-User-Role: ADMIN"
-- =================================================================================

SET search_path TO sani_egitim, public;

DO $$
DECLARE
    v_classroom_12a UUID;
    v_exam_latest   UUID;
    v_teacher_mat   UUID;
    v_teacher_tur   UUID;
    v_teacher_fiz   UUID;
    v_teacher_kim   UUID;
    v_teacher_biy   UUID;
    v_subj_mat      UUID;
    v_subj_tur      UUID;
    v_subj_fiz      UUID;
    v_subj_kim      UUID;
    v_subj_biy      UUID;
BEGIN
    SELECT id INTO v_classroom_12a FROM classrooms WHERE name ILIKE '%12%A%' LIMIT 1;
    SELECT id INTO v_exam_latest   FROM exams ORDER BY exam_date DESC LIMIT 1;

    -- Öğretmenler (bulunamazsa sınıftaki herhangi bir TEACHER veya ADMIN yedek olarak seçilir)
    SELECT id INTO v_teacher_mat FROM users WHERE username = 'ahmet_mat'   LIMIT 1;
    SELECT id INTO v_teacher_tur FROM users WHERE username = 'fatma_turkce' LIMIT 1;
    SELECT id INTO v_teacher_fiz FROM users WHERE username = 'mehmet_fizik' LIMIT 1;
    SELECT id INTO v_teacher_kim FROM users WHERE username = 'ayse_kimya'   LIMIT 1;
    SELECT id INTO v_teacher_biy FROM users WHERE username = 'canan_biyo'   LIMIT 1;

    IF v_teacher_mat IS NULL THEN SELECT id INTO v_teacher_mat FROM users LIMIT 1; END IF;
    v_teacher_tur := COALESCE(v_teacher_tur, v_teacher_mat);
    v_teacher_fiz := COALESCE(v_teacher_fiz, v_teacher_mat);
    v_teacher_kim := COALESCE(v_teacher_kim, v_teacher_mat);
    v_teacher_biy := COALESCE(v_teacher_biy, v_teacher_mat);

    -- Dersler
    SELECT id INTO v_subj_mat FROM subjects WHERE name ILIKE '%Matematik%' OR name ILIKE '%Math%' LIMIT 1;
    SELECT id INTO v_subj_tur FROM subjects WHERE name ILIKE '%Türkçe%'    OR name ILIKE '%Turk%' LIMIT 1;
    SELECT id INTO v_subj_fiz FROM subjects WHERE name ILIKE '%Fizik%'     OR name ILIKE '%Fen%'  LIMIT 1;
    SELECT id INTO v_subj_kim FROM subjects WHERE name ILIKE '%Kimya%'     OR name ILIKE '%Fen%'  LIMIT 1;
    SELECT id INTO v_subj_biy FROM subjects WHERE name ILIKE '%Biyoloji%'  OR name ILIKE '%Fen%'  LIMIT 1;

    IF v_classroom_12a IS NULL THEN
        RAISE EXCEPTION 'sani_egitim şemasında 12-A sınıfı bulunamadı!';
    END IF;

    -- 1) Matematik Zayıf Konular & Etüt Planı
    INSERT INTO teacher_observations (id, teacher_id, classroom_id, subject_id, exam_id, content, tags, version)
    VALUES (
        'eeeeeeee-0000-0000-0000-000000000001',
        v_teacher_mat, v_classroom_12a, v_subj_mat, v_exam_latest,
        '12-A sınıfının son TYT denemesindeki Matematik analizinde zayıf konular netleşti: '
        || '1) Problemler (özellikle Hız-Hareket, Karışım ve Yüzde Problemleri) konusunda denklem kurma hatası yapılıyor. '
        || '2) Fonksiyonlar ve Polinomlar grafik yorumlama sorularında boş bırakma oranı yüksek. '
        || '3) Üslü ve Köklü Sayılar ile Mutlak Değer sorularında işlem dikkatsizliği var. '
        || 'Risk grubundaki öğrenciler (özellikle Kerem Şahin ve Mehmet Öztürk) için Cuma günleri 2 saatlik Temel Cebir ve Problem Çözme Etüdü başlatıldı.',
        '["zayif-konular", "problemler", "fonksiyonlar", "etut-plani"]'::jsonb,
        1
    ) ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content, subject_id = EXCLUDED.subject_id, exam_id = EXCLUDED.exam_id, version = teacher_observations.version + 1;

    -- 2) Türkçe Zayıf Konular & Okuma/Süre Yönetimi
    INSERT INTO teacher_observations (id, teacher_id, classroom_id, subject_id, exam_id, content, tags, version)
    VALUES (
        'eeeeeeee-0000-0000-0000-000000000002',
        v_teacher_tur, v_classroom_12a, v_subj_tur, v_exam_latest,
        '12-A sınıfı Türkçe dersinde iki temel zayıf alan öne çıkıyor: '
        || '1) Paragrafta Anlam (Yardımcı Düşünce ve Paragrafın Yapısı) sorularında öğrenciler çeldirici şıklar arasında kalıp çok vakit kaybediyor. '
        || '2) Dil Bilgisi kısmında Yazım Kuralları, Noktalama İşaretleri ve Fiilimsiler konularında bilgi eksikliği mevcut. '
        || 'Aksiyon olarak her sabah 20 soruluk süreli paragraf rutini ve haftalık dil bilgisi tarama testi uygulanmasına karar verildi.',
        '["zayif-konular", "paragraf", "dil-bilgisi", "sure-yonetimi"]'::jsonb,
        1
    ) ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content, subject_id = EXCLUDED.subject_id, exam_id = EXCLUDED.exam_id, version = teacher_observations.version + 1;

    -- 3) Fizik Zayıf Konular
    INSERT INTO teacher_observations (id, teacher_id, classroom_id, subject_id, exam_id, content, tags, version)
    VALUES (
        'eeeeeeee-0000-0000-0000-000000000003',
        v_teacher_fiz, v_classroom_12a, v_subj_fiz, v_exam_latest,
        '12-A sınıfı Fizik branşında zayıf konular: Optik (Kırılma, Mercekler ve Aydınlanma) ile Elektrik Devreleri (Eşdeğer Direnç ve Lambaların Parlaklığı). '
        || 'Kuvvet ve Hareket grafik sorularında başarı yüksek ancak deney düzeneği yorumlama sorularında kavram yanılgıları görülüyor.',
        '["zayif-konular", "optik", "elektrik"]'::jsonb,
        1
    ) ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content, subject_id = EXCLUDED.subject_id, exam_id = EXCLUDED.exam_id, version = teacher_observations.version + 1;

    -- 4) Kimya Zayıf Konular
    INSERT INTO teacher_observations (id, teacher_id, classroom_id, subject_id, exam_id, content, tags, version)
    VALUES (
        'eeeeeeee-0000-0000-0000-000000000004',
        v_teacher_kim, v_classroom_12a, v_subj_kim, v_exam_latest,
        '12-A sınıfı Kimya dersinde Mol Kavramı, Kimyasal Hesaplamalar ve Kimyasal Türler Arası Etkileşimler (Güçlü/Zayıf Etkileşim ayrımı) en çok yanlış yapılan zayıf konular oldu. '
        || 'Periyodik Sistem konusunda ise sınıf ortalaması beklentinin üzerinde.',
        '["zayif-konular", "mol-kavrami", "etkilesimler"]'::jsonb,
        1
    ) ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content, subject_id = EXCLUDED.subject_id, exam_id = EXCLUDED.exam_id, version = teacher_observations.version + 1;

    -- 5) Biyoloji Zayıf Konular
    INSERT INTO teacher_observations (id, teacher_id, classroom_id, subject_id, exam_id, content, tags, version)
    VALUES (
        'eeeeeeee-0000-0000-0000-000000000005',
        v_teacher_biy, v_classroom_12a, v_subj_biy, v_exam_latest,
        '12-A sınıfı Biyoloji dersinde Kalıtım (Soy Ağaçları ve Eşeye Bağlı Kalıtım) ile Hücre Bölünmeleri (Mitoz ve Mayoz evrelerinin karşılaştırılması) konularında kavram kargaşası yaşanıyor. '
        || 'Görsel şema üzerinden konu tekrarı yapıldı.',
        '["zayif-konular", "kalitim", "hucre-bolunmeleri"]'::jsonb,
        1
    ) ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content, subject_id = EXCLUDED.subject_id, exam_id = EXCLUDED.exam_id, version = teacher_observations.version + 1;

    -- 6) Genel Sınav Stratejisi, Motivasyon ve Turlama Tekniği Gözlemi
    INSERT INTO teacher_observations (id, teacher_id, classroom_id, subject_id, exam_id, content, tags, version)
    VALUES (
        'eeeeeeee-0000-0000-0000-000000000006',
        v_teacher_mat, v_classroom_12a, NULL, v_exam_latest,
        '12-A sınıfı genel sınav stratejisi ve rehberlik gözlemi: Öğrenciler denemenin ilk 90 dakikasında Türkçe ve Sosyal Bilimler testlerinde gereğinden fazla zaman harcadığı için '
        || 'son 30 dakikada yorgunluk ve sınav kaygısı artıyor; Matematik testinin son 10 sorusu ile Fen Bilimleri sorularına yeterli süre kalmıyor. '
        || 'Sınıfa Turlama Tekniği eğitimi verildi ve deneme çözme sırası (branş geçiş süreleri) yeniden yapılandırıldı.',
        '["rehberlik", "sinav-stratejisi", "sure-yonetimi", "turlama-teknigi"]'::jsonb,
        1
    ) ON CONFLICT (id) DO UPDATE SET content = EXCLUDED.content, subject_id = EXCLUDED.subject_id, exam_id = EXCLUDED.exam_id, version = teacher_observations.version + 1;

    RAISE NOTICE '12-A sınıfı için 6 adet pedagojik RAG gözlem senaryosu başarıyla eklendi.';
END $$;

