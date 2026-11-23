-- V9: pgvector embedding kolonu güvencesi (Gemini text-embedding-004 için vector(768)).
DO $$
DECLARE
    cur_type text;
BEGIN
    IF EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector') THEN
        IF NOT EXISTS (
            SELECT 1 FROM information_schema.columns
            WHERE table_schema = current_schema()
              AND table_name = 'rag_documents' AND column_name = 'embedding'
        ) THEN
            ALTER TABLE rag_documents ADD COLUMN embedding vector(768);
        ELSE
            SELECT format_type(a.atttypid, a.atttypmod) INTO cur_type
            FROM pg_attribute a
            JOIN pg_class c ON a.attrelid = c.oid
            JOIN pg_namespace n ON c.relnamespace = n.oid
            WHERE n.nspname = current_schema() AND c.relname = 'rag_documents' AND a.attname = 'embedding';

            IF cur_type IS NOT NULL AND cur_type <> 'vector(768)' THEN
                DROP INDEX IF EXISTS idx_rag_documents_embedding;
                DROP INDEX IF EXISTS idx_rag_documents_embedding_1536;
                ALTER TABLE rag_documents ALTER COLUMN embedding TYPE vector(768) USING NULL;
            END IF;
        END IF;

        IF NOT EXISTS (
            SELECT 1 FROM pg_indexes
            WHERE schemaname = current_schema()
              AND tablename = 'rag_documents' AND indexname = 'idx_rag_documents_embedding_768'
        ) THEN
            BEGIN
                CREATE INDEX idx_rag_documents_embedding_768
                    ON rag_documents USING hnsw (embedding vector_cosine_ops);
            EXCEPTION WHEN OTHERS THEN
                RAISE NOTICE 'HNSW index oluşturulamadı: %', SQLERRM;
            END;
        END IF;
    END IF;
END $$;

