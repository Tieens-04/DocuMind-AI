# ADR-0002: Streaming MinIO Ingestion & Download-Gated Inline Preview

- **Status:** Accepted
- **Date:** 2026-12-03
- **Deciders:** DocuMind AI Engineering

## Context

Enterprise document uploads up to `50MB` (`.pdf`, `.docx`, `.txt`, `.md`) must avoid exhausting JVM container memory (`-XX:MaxRAMPercentage=55.0` inside `1280m` Docker limit), detect duplicate uploads within a department, and guarantee that inline citation previews cannot be accessed after a document is reclassified (`PUBLIC` -> `CONFIDENTIAL`), deleted, or a user's JWT session is revoked.

## Decision

Implement **bounded streaming ingestion** to a **strictly private MinIO bucket** paired with **download-time RBAC-reverified inline streaming**:

1. **Zero-Heap-Buffering Streaming & SHA-256 Deduplication**:
   - Uploads stream through `HashingBoundedInputStream` (`50MB` byte ceiling + incremental SHA-256 digest) directly to MinIO (`MinioStorageService.uploadStream`) using versioned keys (`departments/<deptId>/<uploadUuid>/v<version>/<fileName>`).
   - `(department_id, file_hash)` enforces per-department deduplication (`409 DUPLICATE_DOCUMENT`).
   - Asynchronous extraction on Java 21 Virtual Threads (`DocumentIngestionWorker`) enforces OOXML ZIP bomb limits (`zip-min-inflate-ratio: 0.01`, `zip-max-entry-size-bytes: 104857600`, `zip-max-file-count: 1000`) and closes all `InputStream`/`PDDocument` handles deterministically on Windows/Linux.
2. **Private Bucket & Download-Gated Proxy Endpoint**:
   - `docker-compose.yml` sets `mc anonymous set none` and `MinioBucketPolicyEnforcer` clears any custom bucket policy at startup.
   - Instead of issuing direct browser-facing MinIO S3 presigned URLs, `DocumentController` (`GET /api/v1/documents/{id}/preview-url`) issues short-lived, domain-separated HMAC-SHA256 tokens (`DocumentPreviewTokenService`, JWS `typ = "doc_preview"` using `SHA-256("documind-preview-v1:" + secret)`) pointing to `GET /api/v1/documents/{id}/content?token=...` (with optional `#page=N` PDF anchors).
   - At download time, `DocumentService.streamDocumentContent` re-verifies the required signed preview token, checks Redis revocation (`jti` / user cutoff), validates live PostgreSQL ACL (`DocumentVisibilityPolicy`), and streams bytes (including HTTP `Range` -> `206 Partial Content`) from MinIO through a strict `CSP` (`CSP_INLINE_DOCUMENT` in `SecurityConfig.java`).

## Alternatives Considered

- **Direct MinIO S3 Presigned URLs for Browser Iframes:** Rejected because an already-issued S3 URL remains valid until expiry (`15m`) even if the user is deactivated, their role is downgraded, or the document is reclassified to `CONFIDENTIAL`.
- **In-Memory `byte[]` Multipart Buffering:** Rejected because concurrent `50MB` uploads would spike heap pressure and trigger `OutOfMemoryError` inside `1280m` containers.

## Consequences

- **Positive:**
  - Constant, low JVM heap overhead during `50MB` uploads and HTTP `Range` PDF streaming.
  - Immediate (`0s`) revocation and ACL enforcement at preview download time.
  - Cryptographic domain separation prevents preview tokens from authenticating API endpoints (and vice versa).
- **Negative / Trade-offs:**
  - Document preview bytes flow through the Spring Boot backend rather than directly from MinIO to the browser, adding backend network I/O (mitigated by Java 21 Virtual Threads and bounded chunked streaming).

## Code Anchors

- `backend/src/main/java/com/documind/infrastructure/storage/MinioStorageService.java`
- `backend/src/main/java/com/documind/infrastructure/storage/MinioBucketPolicyEnforcer.java`
- `backend/src/main/java/com/documind/infrastructure/storage/HashingBoundedInputStream.java`
- `backend/src/main/java/com/documind/infrastructure/security/DocumentPreviewTokenService.java`
- `backend/src/main/java/com/documind/service/document/DocumentService.java`
- `backend/src/main/java/com/documind/service/ingestion/DocumentIngestionWorker.java`
