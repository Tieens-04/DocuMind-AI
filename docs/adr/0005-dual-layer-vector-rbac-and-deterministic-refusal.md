# ADR-0005: Dual-Layer Vector RBAC Filtering & Deterministic Zero-Hallucination Refusal

- **Status:** Accepted
- **Date:** 2026-12-03
- **Deciders:** DocuMind AI Engineering

## Context

Enterprise RAG assistants fail catastrophically in two ways: (1) retrieving or citing `CONFIDENTIAL` or cross-department chunks to unauthorized callers, and (2) letting the LLM speculate from parametric memory when no retrieved chunk supports the user's question.

## Decision

Enforce **Defense-in-Depth Vector RBAC** paired with **Java-level Deterministic Refusal** and **Fail-Closed Auth**:

1. **Server-Enforced `Filter.Expression` (`RbacVectorFilterFactory`):**
   - Derives `RbacVectorScope` strictly from `SecurityContextHolder` (never from unvalidated request parameters; non-admin `departmentId` filters fail with `403`):
     - `STANDARD_EMPLOYEE`: `access_level == 'PUBLIC' || (department_id == <dept> && access_level == 'DEPARTMENT')`
     - `DEPARTMENT_MANAGER`: `access_level == 'PUBLIC' || department_id == <dept>`
     - `SYSTEM_ADMIN`: global scope, or strictly narrowed when an admin supplies `departmentId`.
   - Every chunk stored in `pgvector` carries non-null metadata (`document_id`, `file_name`, `department_id`, `access_level`, `doc_version`, `chunk_index`, plus `page_number >= 1` for PDFs; null keys are omitted per `V7` for Spring AI `1.0.3` compatibility).
2. **Java Defense-in-Depth Re-Verification:**
   - `VectorRetrievalService` cross-checks retrieved chunk metadata against live PostgreSQL `DocumentEntity` state (`COMPLETED`, matching `currentVersion`, `DocumentVisibilityPolicy`), and `GroundedSystemPromptService.buildSystemMessage` invokes `rbacScope.assertAllAuthorized(chunks)` before building `<context>` XML delimiters (stripping injected `<context>`/`<document>` tags).
3. **Deterministic Refusal (`0` Answer LLM Calls):**
   - When zero chunks pass admission (`similarityThreshold = 0.58`), `RagChatService` / `RagChatStreamService` short-circuits in Java and immediately returns `RagConstants.SAFE_REFUSAL_MESSAGE` (`"Không tìm thấy thông tin trong tài liệu nội bộ"`) without invoking Groq or Gemini.
4. **Immediate Revocation & Fail-Closed Auth:**
   - `JwtAuthenticationFilter` + `RedisTokenBlacklistService` enforce `0s` revocation on logout, password reset, or role/department updates, failing closed (`503`) when Redis is unreachable; `dev-caller-fallback.enabled` remains `false` in `application.yml`.

## Alternatives Considered

- **Prompt-Only Refusal ("Ask the LLM to say I don't know"):** Rejected because LLMs still hallucinate occasionally and incur unnecessary token spend and latency on out-of-scope queries.
- **SQL-Only Filtering without Java Re-Verification:** Rejected because stale vector chunks or metadata drift during async re-indexing could otherwise leak into prompts.

## Consequences

- **Positive:**
  - Verified **`0.00%` (`0/20`)** Out-of-Scope & RBAC hallucination rate (`10/10 OOS_EXTERNAL`, `10/10 OOS_RBAC`) with `0` Answer LLM calls on abstentions.
  - Verified across real Testcontainers in `VectorRbacRetrievalIntegrationTest`, `Week2CrossGateRbacIntegrationTest`, and `ProdProfileFlywayIsolationIntegrationTest`.
- **Negative / Trade-offs:**
  - Authentication and rate limiting fail closed (`503`) if Redis becomes unavailable rather than degrading to unrevoked stateless JWT acceptance.

## Code Anchors

- `backend/src/main/java/com/documind/service/rag/RbacVectorFilterFactory.java`
- `backend/src/main/java/com/documind/service/rag/VectorRetrievalService.java`
- `backend/src/main/java/com/documind/service/rag/GroundedSystemPromptService.java`
- `backend/src/main/java/com/documind/service/rag/RagConstants.java`
- `backend/src/main/java/com/documind/infrastructure/security/JwtAuthenticationFilter.java`
- `backend/src/main/java/com/documind/service/document/DocumentVisibilityPolicy.java`
