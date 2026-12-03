# LearnIQ Backend

A multi-tenant, event-driven SaaS backend for test-prep academies built with **Java 21**, **Spring Boot 3.3.0**, **Spring Cloud Gateway**, **Spring AI**, **PostgreSQL 16 (`pgvector`)**, and **Apache Kafka**.

---

## 🏗️ Architecture & Services

```text
learniq-backend/
├── common-library/        → Shared DTOs, JWT utils, tenant schema resolvers & interceptors
├── gateway-service/       → Spring Cloud Gateway (:8080) — routing, CORS & JWT validation
├── auth-service/          → Auth, refresh rotation, RBAC & tenant provisioning (:8081)
├── exam-service/          → Exams, net rules, results, analytics, observations & Kafka producer (:8082)
├── notification-service/  → Kafka consumer for async notifications (:8083)
└── ai-service/            → Async AI reports (S3), pgvector RAG pipeline & Admin AI Chat (:8084)
```

---

## ✨ Core Capabilities

- **Schema-per-Tenant Multi-Tenancy:** Isolated PostgreSQL schemas per tenant, migrated via Flyway and resolved per request (`X-Tenant-Id`), with non-transactional provisioning and `SUPER_ADMIN` seeding.
- **Centralized Gateway & RBAC:** `gateway-service` validates JWTs across `SUPER_ADMIN`, `ADMIN`, `TEACHER`, and `STUDENT` routes while exposing read-only public scorecard snapshots (`/api/v1/public/**`).
- **Exam Rules & Analytics:** Configurable net calculation rules (`question_count`, `penalty_divisor`), success-rate subject ranking (`net / question_count`), classroom comparisons, teacher observations, and KVKK-aware leaderboards.
- **Async AI Reports:** `exam-service` publishes report requests to Kafka (`202 Accepted`, with `FAILED → PENDING` retry support); `ai-service` generates Markdown reports and uploads them to S3 / LocalStack.

---

## 🧠 Admin Hybrid RAG & Dynamic Filtering (`ai-service`)

`POST /api/v1/admin/ai/chat` pairs tenant-isolated **pgvector semantic retrieval** (qualitative observations & class summaries) with **live SQL tool calling** (exact nets, rankings, and student scores) so the LLM never hallucinates numbers.

```text
Ingestion: Kafka (class-analysis / teacher-observations) + POST /api/v1/admin/ai/rag/backfill
           → FactDocumentFactory (CLASS_ANALYSIS_FACT / TEACHER_OBSERVATION)
           → SHA-256 + model-sig idempotency → gemini-embedding-001 (768-dim)
           → {tenant}.rag_documents (upsertGuarded + HNSW cosine + deleted_at tombstones)

Query:     RBAC → ChatEntityResolver (TR-aware) → detectFilterConflict() (pre-LLM lock check)
           → Pre-filtered pgvector cosine search (top-k=5, threshold≥0.30)
           → 6 server-locked SQL tools + forced numeric retry → fallback chain & sanitizeAnswer()
```

### Indexing & Data Integrity
- **Event-Driven + Backfill:** `RagIngestConsumer` processes `CLASS_ANALYSIS_COMPLETED`, `TEACHER_OBSERVATION_*`, and deletion events (`EXAM_DELETED`, `CLASSROOM_DELETED`) with `aggregateVersion` ordering and DLT routing. `POST /api/v1/admin/ai/rag/backfill` syncs missing facts and re-embeds outdated model signatures (`gemini-embedding-001@768`).
- **Idempotent & Distributed-Safe:** Skips re-embedding when `(content_hash, embedding_model)` is unchanged; computes embeddings outside DB transactions; writes via atomic `upsertGuarded` (`WHERE EXISTS` live source & `version <= EXCLUDED.version`) and soft-deletes via `deleted_at` tombstones.

### 3-Layer Dynamic Filtering
1. **Deterministic Pre-LLM Entity Resolution (`ChatEntityResolver`):** Resolves Turkish classroom, subject, exam, and student names (including accented/inflected forms like *"matematiğin"*, *"Emre Yıldırım'ın"*) directly to UUIDs before calling the LLM.
2. **Active UI Filter Lock & Conflict Short-Circuit (`AdminChatService`):** Optional UI filters (`classroomId`, `subjectId`, `examId`) act as hard server-side locks (`locked UI filter > tool arg > message entity`). Queries targeting an out-of-scope classroom, student from another classroom, subject, or exam are short-circuited *before* the LLM call with a clear scope warning.
3. **Metadata Pre-Filtered `pgvector` Search (`RagRetrievalService`):** Dynamically adds `deleted_at IS NULL`, `classroom_id = ?`, `subject_id = ?`, and optional `embedding_model IN (...)` to cosine similarity search (`1 - (embedding <=> ?::vector)`). Falls back cleanly to SQL tool-only mode if `pgvector` or embeddings are unavailable.

### Live SQL Tools & Guardrails
- **6 Tenant-Locked Tools (`AdminChatToolService`):** `getClassSubjectTrend`, `getAtRiskStudents`, `compareClassrooms`, `getTenantOverview`, `getTeacherObservations`, `getStudentExamPerformance`.
- **Verification & Sanitization:** Forces one tool-call retry if a numeric/student query returns with `0` tool calls; supports `ai.chat.fallback-models` + `GeminiThoughtSignatureInterceptor`; strips UUIDs, internal tool names, and `Kaynak:` lines via `sanitizeAnswer()`.

---

## 🛠️ Tech Stack

| Layer | Technology |
| :--- | :--- |
| Runtime & Build | Java 21, Maven Multi-Module |
| Framework | Spring Boot `3.3.0`, Spring Cloud `2023.0.2`, Spring AI `1.0.0-M1` |
| Data & Vector | PostgreSQL 16 (`pgvector`), Flyway, Hibernate, Redis 7 |
| Messaging & Storage | Apache Kafka `3.7.0` (KRaft), AWS S3 / LocalStack `3.4` |
| LLM & Embeddings | OpenRouter (default), Google Gemini (`gemini` profile + `gemini-embedding-001`) |

---

## 🚀 Running Locally

**Prerequisites:** Java 21, Maven, Docker

```bash
# 1. Start infrastructure (Postgres+pgvector :5432, Redis :6379, Kafka :9092, LocalStack :4566)
docker-compose up -d

# 2. Configure API keys (.env is auto-loaded by ./mvnw-java21.sh)
cp env.example .env
# Fill OPENROUTER_API_KEY, RAG_EMBEDDING_API_KEY (and optionally AI_CHAT_MODEL / GEMINI_API_KEY)

# 3. Start services (separate terminals)
./mvnw-java21.sh spring-boot:run -pl gateway-service
./mvnw-java21.sh spring-boot:run -pl auth-service
./mvnw-java21.sh spring-boot:run -pl exam-service
./mvnw-java21.sh spring-boot:run -pl ai-service
# Optional: ./mvnw-java21.sh spring-boot:run -pl ai-service -Dspring-boot.run.profiles=gemini
```

---

## 📚 Dev Tools & Docs

- [`README-E2E.md`](README-E2E.md) & [`scripts/dev-tools/test-ai-flow.sh`](scripts/dev-tools/test-ai-flow.sh) — E2E verification & SQL seed scripts under [`scripts/dev-tools/`](scripts/dev-tools/)
- [`docs/openapi.yaml`](docs/openapi.yaml) — OpenAPI specification
- [`docs/rag-v3-implementation-report.md`](docs/rag-v3-implementation-report.md) & [`docs/backend-readiness-audit.md`](docs/backend-readiness-audit.md) — RAG & readiness docs
