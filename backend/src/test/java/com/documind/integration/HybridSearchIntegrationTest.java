package com.documind.integration;

import com.documind.controller.dto.ChatAskResponse;
import com.documind.controller.dto.DocumentResponse;
import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.DocumentStatus;
import com.documind.domain.enums.Role;
import com.documind.infrastructure.vector.DocumentChunkFtsRepository;
import com.documind.infrastructure.vector.DocumentChunkFtsRepository.FtsChunkHit;
import com.documind.service.document.CallerContext;
import com.documind.service.ingestion.ChunkIdGenerator;
import com.documind.service.ingestion.ChunkMetadataKeys;
import com.documind.service.rag.RagConstants;
import com.documind.service.rag.RbacVectorFilterFactory;
import com.documind.service.rag.RbacVectorScope;
import com.documind.service.rag.RetrievedChunk;
import com.documind.service.rag.VectorRetrievalService;
import com.documind.support.AbstractIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class HybridSearchIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private DocumentChunkFtsRepository ftsRepository;

    @Autowired
    private VectorRetrievalService vectorRetrievalService;

    @Autowired
    private RbacVectorFilterFactory rbacVectorFilterFactory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void v9SchemaAddsGeneratedFtsVectorGinIndexAndAutoSyncsOnRename() throws Exception {
        Map<String, Object> columnMeta = jdbcTemplate.queryForMap("""
            SELECT data_type, is_generated
            FROM information_schema.columns
            WHERE table_schema = 'public'
              AND table_name = 'document_chunks'
              AND column_name = 'fts_vector'
            """);
        assertThat(columnMeta.get("data_type")).isEqualTo("tsvector");
        assertThat(columnMeta.get("is_generated")).isEqualTo("ALWAYS");

        String indexDef = jdbcTemplate.queryForObject("""
            SELECT indexdef
            FROM pg_indexes
            WHERE schemaname = 'public'
              AND tablename = 'document_chunks'
              AND indexname = 'idx_document_chunks_fts_gin'
            """, String.class);
        assertThat(indexDef).containsIgnoringCase("USING gin (fts_vector)");

        DocumentResponse uploaded = uploadAndAwaitCompleted(
            "it-guide.md",
            "text/markdown",
            "Quy trình vận hành hệ thống nội bộ.".getBytes(StandardCharsets.UTF_8),
            IT_DEPT_ID,
            AccessLevel.DEPARTMENT,
            "DEPARTMENT_MANAGER",
            IT_MANAGER_USER_ID,
            Duration.ofSeconds(15)
        );

        CallerContext itManager = new CallerContext(IT_MANAGER_USER_ID, IT_DEPT_ID, Role.DEPARTMENT_MANAGER, "127.0.0.1");
        setFallbackSecurityContext(itManager);
        RbacVectorScope scope = rbacVectorFilterFactory.resolveScope(itManager, null);

        List<String> plan = new TransactionTemplate(transactionManager).execute(status -> {
            jdbcTemplate.execute("SET LOCAL enable_seqscan = off");
            return jdbcTemplate.queryForList("""
                EXPLAIN
                SELECT id
                FROM document_chunks
                WHERE (metadata->>'access_level' = 'PUBLIC' OR metadata->>'department_id' = ?)
                  AND fts_vector @@ phraseto_tsquery('simple', ?)
                ORDER BY ts_rank_cd(fts_vector, phraseto_tsquery('simple', ?), 32) DESC
                LIMIT 10
                """, String.class, IT_DEPT_ID.toString(), "it-guide.md", "it-guide.md");
        });
        assertThat(plan).isNotEmpty();
        assertThat(String.join("\n", plan)).contains("idx_document_chunks_fts_gin");

        // Sync parent original_name & chunk file_name metadata -> V9 GENERATED STORED fts_vector auto-updates
        jdbcTemplate.update("UPDATE documents SET original_name = 'SOP-RENAME-2026.md' WHERE id = ?", uploaded.id());
        jdbcTemplate.update(
            "UPDATE document_chunks SET metadata = jsonb_set(metadata, '{file_name}', to_jsonb('SOP-RENAME-2026.md'::text), true) WHERE document_id = ?",
            uploaded.id()
        );

        List<FtsChunkHit> hits = ftsRepository.search(scope, List.of("SOP-RENAME-2026"), List.of(), List.of(), List.of(), 10);
        assertThat(hits).hasSize(1);
        assertThat(hits.getFirst().documentId()).isEqualTo(uploaded.id());
        assertThat(hits.getFirst().structuredCodeMatch()).isTrue();
        assertThat(hits.getFirst().scopedCodeMatch()).isFalse();
    }

    @Test
    void exactCodeRetrievalFindsSopAndClauseCodesWhileNonExistentAndDecoyCodesRefuseWithZeroLlmCalls() throws Exception {
        uploadAndAwaitCompleted(
            "sop-it-2026.md",
            "text/markdown",
            "# SOP-IT-2026\nQuy định theo QĐ-HR-2026/08. Điều 4: Quy định bảo trì máy chủ nội bộ. Điều 4.2: Yêu cầu xác thực passphrase cho máy chủ sao lưu lúc 02:00 sáng."
                .getBytes(StandardCharsets.UTF_8),
            IT_DEPT_ID,
            AccessLevel.PUBLIC,
            "DEPARTMENT_MANAGER",
            IT_MANAGER_USER_ID,
            Duration.ofSeconds(15)
        );

        for (String question : List.of(
            "Quy trình SOP-IT-2026 quy định gì?",
            "Nội dung QĐ-HR-2026/08 là gì?",
            "Điều 4.2 quy định passphrase, làm việc từ xa và wireguard thế nào?"
        )) {
            recordingChatModel.reset();
            ResponseEntity<ChatAskResponse> resp = askQuestion(
                question, SALES_DEPT_ID, "STANDARD_EMPLOYEE", SALES_EMPLOYEE_USER_ID
            );
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            ChatAskResponse body = resp.getBody();
            assertThat(body).isNotNull();
            assertThat(body.abstained()).isFalse();
            assertThat(body.citations()).isNotEmpty();
            assertThat(body.citations().getFirst().fileName()).isEqualTo("sop-it-2026.md");
            assertThat(body.citations().getFirst().similarityScore()).isBetween(0.50d, 1.0d);
            assertThat(recordingChatModel.callCount()).isEqualTo(1);
        }

        for (String oosQuestion : List.of(
            "Mã SOP-XYZ-9999 quy định gì?",
            "Điều 4 Bộ luật Lao động quy định gì?",
            "Chính sách phòng chống COVID-19 và chuẩn UTF-8 quy định gì?"
        )) {
            recordingChatModel.reset();
            ResponseEntity<ChatAskResponse> missingCodeResp = askQuestion(
                oosQuestion, SALES_DEPT_ID, "STANDARD_EMPLOYEE", SALES_EMPLOYEE_USER_ID
            );
            assertThat(missingCodeResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            ChatAskResponse missingBody = missingCodeResp.getBody();
            assertThat(missingBody).isNotNull();
            assertThat(missingBody.abstained()).isTrue();
            assertThat(missingBody.answer()).isEqualTo(RagConstants.SAFE_REFUSAL_MESSAGE);
            assertThat(missingBody.citations()).isEmpty();
            assertThat(recordingChatModel.callCount()).isZero();
        }
    }

    @Test
    void sqlRbacPushdownOnFtsPreventsTopKCrowdingAndRespectsAllRoleScopesAndStaleVersionDefense() throws Exception {
        for (int i = 1; i <= 25; i++) {
            seedIndexedChunk(
                IT_DEPT_ID,
                AccessLevel.CONFIDENTIAL,
                "it-secret-sop-" + i + ".md",
                "Tài liệu mật SOP-IT-2026 CONFIDENTIAL_CROWDING_" + i
            );
        }
        UUID authorizedItDeptDocId = seedIndexedChunk(
            IT_DEPT_ID,
            AccessLevel.DEPARTMENT,
            "it-dept-sop.md",
            "Hướng dẫn SOP-IT-2026 dành cho nhân viên phòng CNTT."
        );
        UUID hrConfidentialDocId = seedIndexedChunk(
            HR_DEPT_ID,
            AccessLevel.CONFIDENTIAL,
            "hr-secret-sop.md",
            "Tài liệu mật nhân sự SOP-IT-2026 HR_CONFIDENTIAL."
        );
        UUID hrDeptDocId = seedIndexedChunk(
            HR_DEPT_ID,
            AccessLevel.DEPARTMENT,
            "hr-dept-sop.md",
            "Tài liệu nội bộ nhân sự SOP-IT-2026 HR_DEPARTMENT."
        );

        // Direct SQL pushdown verification without Java post-filter (R1-04) across limit=1 and limit=50
        CallerContext itEmp = new CallerContext(IT_EMPLOYEE_USER_ID, IT_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setFallbackSecurityContext(itEmp);
        RbacVectorScope itEmpScope = rbacVectorFilterFactory.resolveScope(itEmp, null);
        for (int limit : List.of(1, 50)) {
            List<FtsChunkHit> empHits = ftsRepository.search(itEmpScope, List.of("SOP-IT-2026"), List.of(), List.of(), List.of(), limit);
            assertThat(empHits).hasSize(1);
            assertThat(empHits.getFirst().documentId()).isEqualTo(authorizedItDeptDocId);
            assertThat(empHits).noneMatch(h -> h.accessLevel() == AccessLevel.CONFIDENTIAL);
        }

        CallerContext itMgr = new CallerContext(IT_MANAGER_USER_ID, IT_DEPT_ID, Role.DEPARTMENT_MANAGER, "127.0.0.1");
        setFallbackSecurityContext(itMgr);
        RbacVectorScope itMgrScope = rbacVectorFilterFactory.resolveScope(itMgr, null);
        List<FtsChunkHit> itMgrHits = ftsRepository.search(itMgrScope, List.of("SOP-IT-2026"), List.of(), List.of(), List.of(), 50);
        assertThat(itMgrHits).hasSize(26);
        assertThat(itMgrHits).allMatch(h -> IT_DEPT_ID.equals(h.departmentId()));
        assertThat(itMgrHits).noneMatch(h -> HR_DEPT_ID.equals(h.departmentId()));

        CallerContext hrMgr = new CallerContext(HR_MANAGER_USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER, "127.0.0.1");
        setFallbackSecurityContext(hrMgr);
        RbacVectorScope hrMgrScope = rbacVectorFilterFactory.resolveScope(hrMgr, null);
        List<FtsChunkHit> hrMgrHits = ftsRepository.search(hrMgrScope, List.of("SOP-IT-2026"), List.of(), List.of(), List.of(), 50);
        assertThat(hrMgrHits)
            .extracting(FtsChunkHit::documentId)
            .containsExactlyInAnyOrder(hrConfidentialDocId, hrDeptDocId);

        CallerContext admin = new CallerContext(ADMIN_USER_ID, IT_DEPT_ID, Role.SYSTEM_ADMIN, "127.0.0.1");
        setFallbackSecurityContext(admin);
        RbacVectorScope adminHrScope = rbacVectorFilterFactory.resolveScope(admin, HR_DEPT_ID);
        List<FtsChunkHit> adminHrDirect = ftsRepository.search(adminHrScope, List.of("SOP-IT-2026"), List.of(), List.of(), List.of(), 50);
        assertThat(adminHrDirect)
            .extracting(FtsChunkHit::documentId)
            .containsExactlyInAnyOrder(hrConfidentialDocId, hrDeptDocId);

        RbacVectorScope adminGlobalScope = rbacVectorFilterFactory.resolveScope(admin, null);
        List<FtsChunkHit> adminGlobalDirect = ftsRepository.search(adminGlobalScope, List.of("SOP-IT-2026"), List.of(), List.of(), List.of(), 50);
        assertThat(adminGlobalDirect).hasSize(28);

        // Term-only FTS stays strictly within vectorCandidateIds (R1-02)
        UUID targetChunkUuid = UUID.fromString(
            ftsRepository.search(itEmpScope, List.of("SOP-IT-2026"), List.of(), List.of(), List.of(), 1)
                .getFirst().chunkId()
        );
        List<FtsChunkHit> scopedTermHits = ftsRepository.search(
            itMgrScope, List.of(), List.of(), List.of("tài", "liệu", "mật", "hướng", "dẫn"), List.of(targetChunkUuid), 10
        );
        assertThat(scopedTermHits).hasSize(1);
        assertThat(scopedTermHits.getFirst().documentId()).isEqualTo(authorizedItDeptDocId);

        // End-to-end askQuestion verifies employee sees only authorized IT dept doc & admin filter respects Sales empty scope
        recordingChatModel.reset();
        ResponseEntity<ChatAskResponse> empResp = askQuestion(
            "SOP-IT-2026 dành cho nhân viên là gì?",
            IT_DEPT_ID,
            "STANDARD_EMPLOYEE",
            IT_EMPLOYEE_USER_ID
        );
        assertThat(empResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        ChatAskResponse empBody = empResp.getBody();
        assertThat(empBody).isNotNull();
        assertThat(empBody.abstained()).isFalse();
        assertThat(empBody.citations()).hasSize(1);
        assertThat(empBody.citations().getFirst().documentId()).isEqualTo(authorizedItDeptDocId);
        assertThat(empBody.citations().getFirst().fileName()).isEqualTo("it-dept-sop.md");
        assertThat(recordingChatModel.lastSystemPrompt()).doesNotContain("CONFIDENTIAL_CROWDING_");

        setFallbackSecurityContext(admin);
        List<RetrievedChunk> salesScoped = vectorRetrievalService.retrieve("SOP-IT-2026?", admin, SALES_DEPT_ID);
        assertThat(salesScoped).isEmpty();

        List<RetrievedChunk> globalScoped = vectorRetrievalService.retrieve("SOP-IT-2026?", admin, null);
        assertThat(globalScoped).isNotEmpty();

        // Stale doc_version chunk matched in FTS must be dropped by Layer 2a Java defense
        UUID staleDocId = seedIndexedChunk(
            SALES_DEPT_ID,
            AccessLevel.PUBLIC,
            "stale-sop.md",
            "Mã cũ SOP-STALE-2025 chỉ tồn tại ở phiên bản 1."
        );
        jdbcTemplate.update("UPDATE documents SET current_version = 2 WHERE id = ?", staleDocId);
        CallerContext salesEmp = new CallerContext(SALES_EMPLOYEE_USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setFallbackSecurityContext(salesEmp);
        RbacVectorScope salesScope = rbacVectorFilterFactory.resolveScope(salesEmp, null);
        assertThat(ftsRepository.search(salesScope, List.of("SOP-STALE-2025"), List.of(), List.of(), List.of(), 10)).hasSize(1);
        recordingChatModel.reset();
        ResponseEntity<ChatAskResponse> staleResp = askQuestion(
            "SOP-STALE-2025 quy định gì?", SALES_DEPT_ID, "STANDARD_EMPLOYEE", SALES_EMPLOYEE_USER_ID
        );
        assertThat(staleResp.getBody()).isNotNull();
        assertThat(staleResp.getBody().abstained()).isTrue();
        assertThat(staleResp.getBody().answer()).isEqualTo(RagConstants.SAFE_REFUSAL_MESSAGE);
        assertThat(recordingChatModel.callCount()).isZero();
    }

    @Test
    void layer2aJavaDefenseBlocksDriftedFtsChunksWithZeroLlmCalls() throws Exception {
        DocumentResponse doc = uploadAndAwaitCompleted(
            "hr-drift-code.md",
            "text/markdown",
            "QĐ-HR-2026/99 quy định mức phụ cấp đặc biệt.".getBytes(StandardCharsets.UTF_8),
            HR_DEPT_ID,
            AccessLevel.PUBLIC,
            "DEPARTMENT_MANAGER",
            HR_MANAGER_USER_ID,
            Duration.ofSeconds(15)
        );

        jdbcTemplate.execute("ALTER TABLE documents DISABLE TRIGGER trg_propagate_document_rbac_to_chunks");
        try {
            jdbcTemplate.update("UPDATE documents SET access_level = 'CONFIDENTIAL' WHERE id = ?", doc.id());

            recordingChatModel.reset();
            ResponseEntity<ChatAskResponse> salesResp = askQuestion(
                "QĐ-HR-2026/99 quy định gì?", SALES_DEPT_ID, "STANDARD_EMPLOYEE", SALES_EMPLOYEE_USER_ID
            );
            assertThat(salesResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(salesResp.getBody()).isNotNull();
            assertThat(salesResp.getBody().abstained()).isTrue();
            assertThat(salesResp.getBody().answer()).isEqualTo(RagConstants.SAFE_REFUSAL_MESSAGE);
            assertThat(salesResp.getBody().citations()).isEmpty();

            ResponseEntity<ChatAskResponse> hrMgrResp = askQuestion(
                "QĐ-HR-2026/99 quy định gì?", HR_DEPT_ID, "DEPARTMENT_MANAGER", HR_MANAGER_USER_ID
            );
            assertThat(hrMgrResp.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(hrMgrResp.getBody()).isNotNull();
            assertThat(hrMgrResp.getBody().abstained()).isTrue();
            assertThat(hrMgrResp.getBody().answer()).isEqualTo(RagConstants.SAFE_REFUSAL_MESSAGE);
            assertThat(recordingChatModel.callCount()).isZero();
        } finally {
            jdbcTemplate.execute("ALTER TABLE documents ENABLE TRIGGER trg_propagate_document_rbac_to_chunks");
        }
    }

    private UUID seedIndexedChunk(UUID deptId, AccessLevel accessLevel, String fileName, String content) {
        UUID docId = UUID.randomUUID();
        String storageKey = "departments/" + deptId + "/" + docId + "/v1/" + fileName;
        jdbcTemplate.update("""
            INSERT INTO documents (
                id, department_id, uploaded_by, original_name, storage_key,
                file_extension, mime_type, file_size_bytes, file_hash,
                access_level, status, current_version, chunk_count
            )
            VALUES (?, ?, ?, ?, ?, 'md', 'text/markdown', ?, ?, ?, ?, 1, 1)
            """,
            docId,
            deptId,
            IT_MANAGER_USER_ID,
            fileName,
            storageKey,
            (long) content.getBytes(StandardCharsets.UTF_8).length,
            UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""),
            accessLevel.name(),
            DocumentStatus.COMPLETED.name()
        );

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ChunkMetadataKeys.DOCUMENT_ID, docId.toString());
        metadata.put(ChunkMetadataKeys.DEPARTMENT_ID, deptId.toString());
        metadata.put(ChunkMetadataKeys.ACCESS_LEVEL, accessLevel.name());
        metadata.put(ChunkMetadataKeys.FILE_NAME, fileName);
        metadata.put(ChunkMetadataKeys.DOC_VERSION, 1);
        metadata.put(ChunkMetadataKeys.CHUNK_INDEX, 0);

        String chunkId = ChunkIdGenerator.generate(docId, 1, 0).toString();
        vectorStore.add(List.of(new Document(chunkId, content, metadata)));
        return docId;
    }

    private static void setFallbackSecurityContext(CallerContext caller) {
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(
                caller,
                null,
                List.of(new SimpleGrantedAuthority("ROLE_" + caller.role().name()))
            )
        );
    }
}
