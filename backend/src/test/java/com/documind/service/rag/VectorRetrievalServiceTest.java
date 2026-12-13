package com.documind.service.rag;

import com.documind.controller.dto.CitationDto;
import com.documind.domain.entity.DepartmentEntity;
import com.documind.domain.entity.DocumentEntity;
import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.DocumentStatus;
import com.documind.domain.enums.Role;
import com.documind.domain.model.CitationPayload;
import com.documind.exception.AuthenticationRequiredException;
import com.documind.exception.DocumentAccessDeniedException;
import com.documind.exception.InvalidChatRequestException;
import com.documind.infrastructure.security.CustomUserDetails;
import com.documind.infrastructure.security.DocumentPreviewTokenService;
import com.documind.infrastructure.vector.DocumentChunkFtsRepository;
import com.documind.infrastructure.vector.DocumentChunkFtsRepository.FtsChunkHit;
import com.documind.repository.DocumentRepository;
import com.documind.service.document.CallerContext;
import com.documind.service.ingestion.ChunkMetadataKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.lang.reflect.Method;
import java.text.Normalizer;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyIterable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(OutputCaptureExtension.class)
class VectorRetrievalServiceTest {

    private static final UUID HR_DEPT_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID IT_DEPT_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID SALES_DEPT_ID = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID USER_ID = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private static final UUID ADMIN_USER_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");

    private VectorStore vectorStore;
    private DocumentRepository documentRepository;
    private DocumentPreviewTokenService previewTokenService;
    private RbacVectorFilterFactory rbacVectorFilterFactory;
    private RagProperties properties;
    private VectorRetrievalService retrievalService;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        vectorStore = mock(VectorStore.class);
        documentRepository = mock(DocumentRepository.class);
        previewTokenService = mock(DocumentPreviewTokenService.class);
        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("dev");
        env.setProperty("documind.security.dev-caller-fallback.enabled", "false");
        rbacVectorFilterFactory = new RbacVectorFilterFactory(env);
        properties = RagProperties.defaults();
        retrievalService = new VectorRetrievalService(
            providerOf(vectorStore),
            providerOf(documentRepository),
            previewTokenService,
            rbacVectorFilterFactory,
            properties
        );
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void ragPropertiesDefaultsAndBoundsValidation() {
        RagProperties defaults = RagProperties.defaults();
        assertThat(defaults.retrieval().topK()).isEqualTo(5);
        assertThat(defaults.retrieval().similarityThreshold()).isEqualTo(0.58d);
        assertThat(defaults.retrieval().overfetchMultiplier()).isEqualTo(2);
        assertThat(defaults.retrieval().maxExcerptChars()).isEqualTo(500);
        assertThat(defaults.retrieval().candidateFetchLimit()).isEqualTo(10);
        assertThat(defaults.llm().maxQuestionChars()).isEqualTo(4000);
        assertThat(defaults.llm().fallbackEnabled()).isTrue();

        assertThatThrownBy(() -> new RagProperties.RetrievalProperties(0, 0.65d, 2, 500))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.RetrievalProperties(21, 0.65d, 2, 500))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.RetrievalProperties(5, -0.01d, 2, 500))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.RetrievalProperties(5, 1.01d, 2, 500))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.RetrievalProperties(5, Double.NaN, 2, 500))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.RetrievalProperties(5, 0.65d, 0, 500))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.RetrievalProperties(5, 0.65d, 6, 500))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.RetrievalProperties(5, 0.65d, 2, 49))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.LlmProperties(9, true))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void buildRbacFilterEnforcesRoleMatrixAndRejectsMissingDepartmentForNonAdmin() {
        CallerContext employee = new CallerContext(USER_ID, HR_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        Filter.Expression employeeFilter = retrievalService.buildRbacFilter(employee);
        assertThat(employeeFilter.type()).isEqualTo(Filter.ExpressionType.OR);
        assertThat(employeeFilter.left()).isEqualTo(new Filter.Expression(
            Filter.ExpressionType.EQ,
            new Filter.Key(ChunkMetadataKeys.ACCESS_LEVEL),
            new Filter.Value("PUBLIC")
        ));
        assertThat(employeeFilter.right()).isEqualTo(new Filter.Expression(
            Filter.ExpressionType.AND,
            new Filter.Expression(
                Filter.ExpressionType.EQ,
                new Filter.Key(ChunkMetadataKeys.DEPARTMENT_ID),
                new Filter.Value(HR_DEPT_ID.toString())
            ),
            new Filter.Expression(
                Filter.ExpressionType.EQ,
                new Filter.Key(ChunkMetadataKeys.ACCESS_LEVEL),
                new Filter.Value("DEPARTMENT")
            )
        ));

        CallerContext manager = new CallerContext(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER, "127.0.0.1");
        Filter.Expression managerFilter = retrievalService.buildRbacFilter(manager);
        assertThat(managerFilter.type()).isEqualTo(Filter.ExpressionType.OR);
        assertThat(managerFilter.left()).isEqualTo(new Filter.Expression(
            Filter.ExpressionType.EQ,
            new Filter.Key(ChunkMetadataKeys.ACCESS_LEVEL),
            new Filter.Value("PUBLIC")
        ));
        assertThat(managerFilter.right()).isEqualTo(new Filter.Expression(
            Filter.ExpressionType.EQ,
            new Filter.Key(ChunkMetadataKeys.DEPARTMENT_ID),
            new Filter.Value(HR_DEPT_ID.toString())
        ));

        CallerContext adminWithoutDept = new CallerContext(ADMIN_USER_ID, null, Role.SYSTEM_ADMIN, "127.0.0.1");
        Filter.Expression adminFilter = retrievalService.buildRbacFilter(adminWithoutDept);
        assertThat(adminFilter.type()).isEqualTo(Filter.ExpressionType.IN);
        assertThat(adminFilter.left()).isEqualTo(new Filter.Key(ChunkMetadataKeys.ACCESS_LEVEL));
        assertThat(adminFilter.right()).isEqualTo(new Filter.Value(List.of("PUBLIC", "DEPARTMENT", "CONFIDENTIAL")));

        assertThatThrownBy(() -> retrievalService.buildRbacFilter(null))
            .isInstanceOf(InvalidChatRequestException.class);
        assertThatThrownBy(() -> retrievalService.buildRbacFilter(new CallerContext(USER_ID, HR_DEPT_ID, null, null)))
            .isInstanceOf(InvalidChatRequestException.class);
        assertThatThrownBy(() -> retrievalService.buildRbacFilter(new CallerContext(USER_ID, null, Role.STANDARD_EMPLOYEE, null)))
            .isInstanceOf(InvalidChatRequestException.class);
        assertThatThrownBy(() -> retrievalService.buildRbacFilter(new CallerContext(USER_ID, null, Role.DEPARTMENT_MANAGER, null)))
            .isInstanceOf(InvalidChatRequestException.class);
    }

    @Test
    void retrieveFailsClosedWhenSecurityContextIsMissingOrMismatched() {
        CallerContext hrEmployee = new CallerContext(USER_ID, HR_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");

        assertThatThrownBy(() -> retrievalService.retrieve("Quy định nghỉ phép?", hrEmployee))
            .isInstanceOf(AuthenticationRequiredException.class);

        setJwtPrincipal(USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE);
        assertThatThrownBy(() -> retrievalService.retrieve("Quy định nghỉ phép?", hrEmployee))
            .isInstanceOf(DocumentAccessDeniedException.class);

        assertThatThrownBy(() -> retrievalService.retrieve(
            "Quy định nghỉ phép?",
            new CallerContext(USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1"),
            HR_DEPT_ID
        )).isInstanceOf(DocumentAccessDeniedException.class);

        verifyNoInteractions(vectorStore, documentRepository, previewTokenService);
    }

    @Test
    void retrieveNormalizesNfcCallsVectorStoreOnceAndFiltersOutProcessingStaleAndUnauthorizedChunks() throws Exception {
        CallerContext hrEmployee = new CallerContext(USER_ID, HR_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setJwtPrincipal(USER_ID, HR_DEPT_ID, Role.STANDARD_EMPLOYEE);
        UUID validPdfId = UUID.randomUUID();
        UUID processingDocId = UUID.randomUUID();
        UUID staleDocId = UUID.randomUUID();
        UUID confidentialDocId = UUID.randomUUID();
        UUID publicMdId = UUID.randomUUID();

        Document validPdfChunk = chunk(
            validPdfId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "hr-handbook.pdf", 2, 0, 3, null, 0.91d,
            "Nhân viên chính thức được hưởng 12 ngày nghỉ phép nguyên lương mỗi năm."
        );
        Document processingChunk = chunk(
            processingDocId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "draft-policy.pdf", 1, 0, 1, null, 0.95d,
            "Bản nháp đang xử lý chưa hoàn tất."
        );
        Document staleVersionChunk = chunk(
            staleDocId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "updated-policy.pdf", 1, 0, 2, null, 0.89d,
            "Nội dung phiên bản v1 đã lỗi thời."
        );
        Document leakedConfidentialChunk = chunk(
            confidentialDocId, HR_DEPT_ID, AccessLevel.CONFIDENTIAL, "salary-secret.pdf", 1, 0, 1, null, 0.93d,
            "Thông tin lương bí mật chỉ dành cho quản lý."
        );
        Document publicMdChunk = chunk(
            publicMdId, IT_DEPT_ID, AccessLevel.PUBLIC, "remote-policy.md", 1, 1, null, "Hybrid Policy", 0.78d,
            "Nhân viên có thể làm việc từ xa tối đa 2 ngày mỗi tuần."
        );

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
            .thenReturn(List.of(processingChunk, leakedConfidentialChunk, validPdfChunk, staleVersionChunk, publicMdChunk));

        DocumentEntity validPdfEntity = docEntity(validPdfId, HR_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 2, "hr-handbook.pdf", "departments/hr/1/v2/hr-handbook.pdf");
        DocumentEntity processingEntity = docEntity(processingDocId, HR_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.PROCESSING, 1, "draft-policy.pdf", "departments/hr/2/v1/draft-policy.pdf");
        DocumentEntity staleEntity = docEntity(staleDocId, HR_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 2, "updated-policy.pdf", "departments/hr/3/v2/updated-policy.pdf");
        DocumentEntity publicMdEntity = docEntity(publicMdId, IT_DEPT_ID, AccessLevel.PUBLIC, DocumentStatus.COMPLETED, 1, "remote-policy.md", "departments/it/5/v1/remote-policy.md");

        when(documentRepository.findAllById(anyIterable()))
            .thenReturn(List.of(validPdfEntity, processingEntity, staleEntity, publicMdEntity));

        String pdfSignedUrl = "http://localhost:8081/api/v1/documents/" + validPdfId + "/content?token=tok-pdf";
        String mdSignedUrl = "http://localhost:8081/api/v1/documents/" + publicMdId + "/content?token=tok-md";
        OffsetDateTime exp = OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(15);
        when(previewTokenService.issuePreviewUrl(validPdfId, 2, hrEmployee))
            .thenReturn(new DocumentPreviewTokenService.IssuedPreviewUrl(pdfSignedUrl, "tok-pdf", exp));
        when(previewTokenService.issuePreviewUrl(publicMdId, 1, hrEmployee))
            .thenReturn(new DocumentPreviewTokenService.IssuedPreviewUrl(mdSignedUrl, "tok-md", exp));

        String nfdQuestion = Normalizer.normalize("  Quy định nghỉ phép năm?  ", Normalizer.Form.NFD);
        List<RetrievedChunk> results = retrievalService.retrieve(nfdQuestion, hrEmployee);

        ArgumentCaptor<SearchRequest> searchCaptor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(searchCaptor.capture());
        SearchRequest capturedRequest = searchCaptor.getValue();
        assertThat(Normalizer.isNormalized(capturedRequest.getQuery(), Normalizer.Form.NFC)).isTrue();
        assertThat(capturedRequest.getQuery()).isEqualTo("Quy định nghỉ phép năm?");
        assertThat(capturedRequest.getTopK()).isEqualTo(10);
        assertThat(capturedRequest.getSimilarityThreshold()).isEqualTo(0.58d);
        assertThat(capturedRequest.getFilterExpression()).isEqualTo(retrievalService.buildRbacFilter(hrEmployee));

        verify(documentRepository, times(1)).findAllById(anyIterable());
        assertThat(results).hasSize(2);

        RetrievedChunk first = results.get(0);
        assertThat(first.documentId()).isEqualTo(validPdfId);
        assertThat(first.departmentId()).isEqualTo(HR_DEPT_ID);
        assertThat(first.accessLevel()).isEqualTo(AccessLevel.DEPARTMENT);
        assertThat(first.citation().docVersion()).isEqualTo(2);
        assertThat(first.citation().fileName()).isEqualTo("hr-handbook.pdf");
        assertThat(first.citation().pageNumber()).isEqualTo(3);
        assertThat(first.citation().similarityScore()).isEqualTo(0.91d);
        assertThat(first.citation().presignedUrl()).isEqualTo(pdfSignedUrl + "#page=3");

        RetrievedChunk second = results.get(1);
        assertThat(second.documentId()).isEqualTo(publicMdId);
        assertThat(second.departmentId()).isEqualTo(IT_DEPT_ID);
        assertThat(second.accessLevel()).isEqualTo(AccessLevel.PUBLIC);
        assertThat(second.citation().fileName()).isEqualTo("remote-policy.md");
        assertThat(second.citation().pageNumber()).isNull();
        assertThat(second.citation().sectionHeading()).isEqualTo("Hybrid Policy");
        assertThat(second.citation().presignedUrl()).isEqualTo(mdSignedUrl);

        verify(previewTokenService, times(1)).issuePreviewUrl(validPdfId, 2, hrEmployee);
        verify(previewTokenService, times(1)).issuePreviewUrl(publicMdId, 1, hrEmployee);
    }

    @Test
    void defenseInDepthDropsUnauthorizedMetadataAndDriftedParentChunksWithoutCrashing(CapturedOutput output) {
        CallerContext salesEmployee = new CallerContext(USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setJwtPrincipal(USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE);

        UUID leakedHrDocId = UUID.randomUUID();
        UUID driftedDocId = UUID.randomUUID();
        UUID corruptMetaDocId = UUID.randomUUID();
        UUID validSalesDocId = UUID.randomUUID();

        // 1. Misbehaving vector store returns HR DEPARTMENT chunk to SALES viewer -> dropped before DB lookup
        Document leakedHrChunk = chunk(
            leakedHrDocId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "hr-internal.pdf", 1, 0, 1, null, 0.96d,
            "Nội bộ phòng HR bí mật không được ghi log."
        );
        // 2. Chunk metadata still says PUBLIC, but parent DocumentEntity was reclassified to CONFIDENTIAL (race) -> dropped!
        Document driftedChunk = chunk(
            driftedDocId, HR_DEPT_ID, AccessLevel.PUBLIC, "reclassified.pdf", 1, 0, 1, null, 0.94d,
            "Tài liệu vừa nâng cấp mật tuyệt đối."
        );
        // 3. Chunk with corrupt/missing access_level metadata -> dropped!
        Map<String, Object> corruptMetadata = new LinkedHashMap<>();
        corruptMetadata.put(ChunkMetadataKeys.DOCUMENT_ID, corruptMetaDocId.toString());
        corruptMetadata.put(ChunkMetadataKeys.DEPARTMENT_ID, SALES_DEPT_ID.toString());
        corruptMetadata.put(ChunkMetadataKeys.ACCESS_LEVEL, "UNKNOWN_LEVEL");
        corruptMetadata.put(ChunkMetadataKeys.DOC_VERSION, 1);
        corruptMetadata.put(ChunkMetadataKeys.CHUNK_INDEX, 0);
        Document corruptChunk = Document.builder()
            .id(UUID.randomUUID().toString())
            .text("Corrupt metadata secret body")
            .metadata(corruptMetadata)
            .score(0.95d)
            .build();
        // 4. Legitimate SALES DEPARTMENT chunk -> survives!
        Document validSalesChunk = chunk(
            validSalesDocId, SALES_DEPT_ID, AccessLevel.DEPARTMENT, "sales-playbook.pdf", 1, 0, 2, null, 0.85d,
            "Chính sách hoa hồng phòng kinh doanh."
        );

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
            .thenReturn(List.of(leakedHrChunk, driftedChunk, corruptChunk, validSalesChunk));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(driftedDocId, HR_DEPT_ID, AccessLevel.CONFIDENTIAL, DocumentStatus.COMPLETED, 1, "reclassified.pdf", "departments/hr/r/v1/reclassified.pdf"),
            docEntity(validSalesDocId, SALES_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 1, "sales-playbook.pdf", "departments/sales/s/v1/sales-playbook.pdf")
        ));

        List<RetrievedChunk> results = retrievalService.retrieve("Chính sách kinh doanh?", salesEmployee);

        assertThat(results).hasSize(1);
        assertThat(results.getFirst().documentId()).isEqualTo(validSalesDocId);
        assertThat(results.getFirst().departmentId()).isEqualTo(SALES_DEPT_ID);
        assertThat(results.getFirst().accessLevel()).isEqualTo(AccessLevel.DEPARTMENT);

        assertThat(output.getOut())
            .contains("SECURITY_ALERT action=VECTOR_RBAC_POST_FILTER_DROP reason=CHUNK_METADATA_UNAUTHORIZED")
            .contains("SECURITY_ALERT action=VECTOR_CHUNK_INVALID_RBAC_METADATA")
            .contains("SECURITY_ALERT action=VECTOR_RBAC_POST_FILTER_DROP reason=PARENT_UNAUTHORIZED")
            .doesNotContain("Nội bộ phòng HR bí mật không được ghi log")
            .doesNotContain("Tài liệu vừa nâng cấp mật tuyệt đối")
            .doesNotContain("Corrupt metadata secret body");
    }

    @Test
    void defenseInDepthDropsDriftedMetadataEvenWhenParentIsAuthorizedAndLogsSecurityAlert(CapturedOutput output) {
        // Case 1: HR Manager is authorized for both PUBLIC and CONFIDENTIAL in HR, yet chunk vs parent access_level drift must fail closed
        CallerContext hrManager = new CallerContext(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER, "127.0.0.1");
        setJwtPrincipal(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER);

        UUID accessDriftDocId = UUID.randomUUID();
        Document accessDriftedChunk = chunk(
            accessDriftDocId, HR_DEPT_ID, AccessLevel.PUBLIC, "hr-access-drift.pdf", 1, 0, 1, null, 0.94d,
            "Nội dung mật HR không được rò vào log khi drift accessLevel."
        );
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
            .thenReturn(List.of(accessDriftedChunk));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(accessDriftDocId, HR_DEPT_ID, AccessLevel.CONFIDENTIAL, DocumentStatus.COMPLETED, 1, "hr-access-drift.pdf", "departments/hr/d/v1/hr-access-drift.pdf")
        ));

        List<RetrievedChunk> hrManagerResults = retrievalService.retrieve("Chính sách lương?", hrManager);
        assertThat(hrManagerResults).isEmpty();

        // Case 2: SYSTEM_ADMIN global is authorized for all departments, yet chunk vs parent department_id drift must fail closed
        CallerContext admin = new CallerContext(ADMIN_USER_ID, IT_DEPT_ID, Role.SYSTEM_ADMIN, "127.0.0.1");
        setJwtPrincipal(ADMIN_USER_ID, IT_DEPT_ID, Role.SYSTEM_ADMIN);

        UUID deptDriftDocId = UUID.randomUUID();
        Document deptDriftedChunk = chunk(
            deptDriftDocId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "transferred-doc.pdf", 1, 0, 1, null, 0.92d,
            "Nội dung chuyển phòng ban không được rò vào log khi drift departmentId."
        );
        when(vectorStore.similaritySearch(any(SearchRequest.class)))
            .thenReturn(List.of(deptDriftedChunk));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(deptDriftDocId, SALES_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 1, "transferred-doc.pdf", "departments/sales/t/v1/transferred-doc.pdf")
        ));

        List<RetrievedChunk> adminResults = retrievalService.retrieve("Tài liệu chuyển phòng?", admin);
        assertThat(adminResults).isEmpty();

        assertThat(output.getOut())
            .contains("SECURITY_ALERT action=VECTOR_RBAC_POST_FILTER_DROP reason=CHUNK_PARENT_METADATA_DRIFT")
            .doesNotContain("Nội dung mật HR không được rò vào log khi drift accessLevel")
            .doesNotContain("Nội dung chuyển phòng ban không được rò vào log khi drift departmentId");
    }

    @Test
    void defenseInDepthReturnsEmptyWhenAllReturnedChunksAreUnauthorizedWithoutQueryingDatabase() {
        CallerContext salesEmployee = new CallerContext(USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setJwtPrincipal(USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE);

        Document leakedHrChunk = chunk(
            UUID.randomUUID(), HR_DEPT_ID, AccessLevel.DEPARTMENT, "hr-only.pdf", 1, 0, 1, null, 0.95d,
            "Tài liệu nội bộ phòng HR."
        );
        Document leakedConfidentialChunk = chunk(
            UUID.randomUUID(), SALES_DEPT_ID, AccessLevel.CONFIDENTIAL, "sales-secret.pdf", 1, 0, 1, null, 0.92d,
            "Bí mật kinh doanh."
        );

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
            .thenReturn(List.of(leakedHrChunk, leakedConfidentialChunk));

        List<RetrievedChunk> results = retrievalService.retrieve("Chính sách nội bộ?", salesEmployee);

        assertThat(results).isEmpty();
        verifyNoInteractions(documentRepository, previewTokenService);
    }

    @Test
    void retrieveSupportsAdminScopedDepartmentFilterAndDropsOutOfScopeChunksInJava() {
        CallerContext admin = new CallerContext(ADMIN_USER_ID, IT_DEPT_ID, Role.SYSTEM_ADMIN, "127.0.0.1");
        setJwtPrincipal(ADMIN_USER_ID, IT_DEPT_ID, Role.SYSTEM_ADMIN);

        UUID hrDocId = UUID.randomUUID();
        UUID salesPublicDocId = UUID.randomUUID();
        Document hrConfidentialChunk = chunk(
            hrDocId, HR_DEPT_ID, AccessLevel.CONFIDENTIAL, "hr-comp.pdf", 1, 0, 1, null, 0.91d,
            "Bảng lương phòng nhân sự."
        );
        Document salesPublicChunk = chunk(
            salesPublicDocId, SALES_DEPT_ID, AccessLevel.PUBLIC, "company-news.pdf", 1, 0, 1, null, 0.93d,
            "Thông báo chung từ Sales."
        );

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
            .thenReturn(List.of(salesPublicChunk, hrConfidentialChunk));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(hrDocId, HR_DEPT_ID, AccessLevel.CONFIDENTIAL, DocumentStatus.COMPLETED, 1, "hr-comp.pdf", "departments/hr/c/v1/hr-comp.pdf")
        ));

        List<RetrievedChunk> results = retrievalService.retrieve("Bảng lương?", admin, HR_DEPT_ID);

        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(captor.capture());
        assertThat(captor.getValue().getFilterExpression())
            .isEqualTo(RbacVectorFilterFactory.buildFilterExpression(admin, HR_DEPT_ID));

        assertThat(results).hasSize(1);
        assertThat(results.getFirst().documentId()).isEqualTo(hrDocId);
        assertThat(results.getFirst().departmentId()).isEqualTo(HR_DEPT_ID);
        assertThat(results.getFirst().accessLevel()).isEqualTo(AccessLevel.CONFIDENTIAL);
    }

    @Test
    void retrieveMethodsDeclarePreAuthorizeAnnotation() throws NoSuchMethodException {
        Method twoArg = VectorRetrievalService.class.getMethod("retrieve", String.class, CallerContext.class);
        Method threeArg = VectorRetrievalService.class.getMethod("retrieve", String.class, CallerContext.class, UUID.class);
        Method scopeArg = VectorRetrievalService.class.getMethod("retrieve", String.class, RbacVectorScope.class);
        for (Method method : List.of(twoArg, threeArg, scopeArg)) {
            PreAuthorize annotation = method.getAnnotation(PreAuthorize.class);
            assertThat(annotation)
                .as("@PreAuthorize must be declared on %s", method)
                .isNotNull();
            assertThat(annotation.value())
                .contains("SYSTEM_ADMIN")
                .contains("DEPARTMENT_MANAGER")
                .contains("STANDARD_EMPLOYEE");
        }
    }

    @Test
    void retrieveRejectsBlankOrNullByteQuestionsWithoutCallingVectorStore() {
        CallerContext hrEmployee = new CallerContext(USER_ID, HR_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setJwtPrincipal(USER_ID, HR_DEPT_ID, Role.STANDARD_EMPLOYEE);
        assertThatThrownBy(() -> retrievalService.retrieve("   \n\t ", hrEmployee))
            .isInstanceOf(InvalidChatRequestException.class);
        assertThatThrownBy(() -> retrievalService.retrieve("Câu hỏi\0độc hại", hrEmployee))
            .isInstanceOf(InvalidChatRequestException.class);
        verifyNoInteractions(vectorStore, documentRepository, previewTokenService);
    }

    @Test
    void retrieveCapsResultsToTopKAndMemoizesPresignedUrlPerDocument() throws Exception {
        RagProperties customProps = new RagProperties(
            new RagProperties.RetrievalProperties(2, 0.65d, 2, 500),
            new RagProperties.LlmProperties(4000, true)
        );
        VectorRetrievalService customService = new VectorRetrievalService(
            providerOf(vectorStore),
            providerOf(documentRepository),
            previewTokenService,
            rbacVectorFilterFactory,
            customProps
        );
        CallerContext manager = new CallerContext(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER, "127.0.0.1");
        setJwtPrincipal(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER);

        UUID doc1Id = UUID.randomUUID();
        UUID doc2Id = UUID.randomUUID();
        Document c1 = chunk(doc1Id, HR_DEPT_ID, AccessLevel.DEPARTMENT, "policy.pdf", 1, 0, 2, null, 0.94d, "Page 2 text");
        Document c2 = chunk(doc1Id, HR_DEPT_ID, AccessLevel.DEPARTMENT, "policy.pdf", 1, 1, 5, null, 0.87d, "Page 5 text");
        Document c3 = chunk(doc2Id, IT_DEPT_ID, AccessLevel.PUBLIC, "guide.pdf", 1, 0, 1, null, 0.75d, "Page 1 guide");

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(c1, c2, c3));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(doc1Id, HR_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 1, "policy.pdf", "departments/hr/1/v1/policy.pdf"),
            docEntity(doc2Id, IT_DEPT_ID, AccessLevel.PUBLIC, DocumentStatus.COMPLETED, 1, "guide.pdf", "departments/it/2/v1/guide.pdf")
        ));

        String doc1Url = "http://localhost:8081/api/v1/documents/" + doc1Id + "/content?token=sig1";
        when(previewTokenService.issuePreviewUrl(doc1Id, 1, manager))
            .thenReturn(new DocumentPreviewTokenService.IssuedPreviewUrl(doc1Url, "sig1", OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(15)));

        List<RetrievedChunk> hits = customService.retrieve("Quy định nghỉ phép", manager);

        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).citation().pageNumber()).isEqualTo(2);
        assertThat(hits.get(0).citation().presignedUrl()).isEqualTo(doc1Url + "#page=2");
        assertThat(hits.get(1).citation().pageNumber()).isEqualTo(5);
        assertThat(hits.get(1).citation().presignedUrl()).isEqualTo(doc1Url + "#page=5");
        verify(previewTokenService, times(1)).issuePreviewUrl(any(), org.mockito.ArgumentMatchers.anyInt(), any());
    }

    @Test
    void retrieveTruncatesExcerptSafelyAndHandlesPresignFailureGracefully() {
        RagProperties shortExcerptProps = new RagProperties(
            new RagProperties.RetrievalProperties(5, 0.65d, 2, 60),
            new RagProperties.LlmProperties(4000, true)
        );
        VectorRetrievalService service = new VectorRetrievalService(
            providerOf(vectorStore),
            providerOf(documentRepository),
            previewTokenService,
            rbacVectorFilterFactory,
            shortExcerptProps
        );
        CallerContext manager = new CallerContext(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER, "127.0.0.1");
        setJwtPrincipal(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER);

        UUID docId = UUID.randomUUID();
        String longText = "Quy định thưởng hiệu suất quý năm 2026 dành cho kỹ sư phần mềm \uD83D\uDE00 cùng các phụ cấp bổ sung.";
        Document hit = chunk(docId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "bonus.pdf", 1, 0, 4, null, 0.88d, longText);

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(hit));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(docId, HR_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 1, "bonus.pdf", "departments/hr/9/v1/bonus.pdf")
        ));
        when(previewTokenService.issuePreviewUrl(any(), org.mockito.ArgumentMatchers.anyInt(), any()))
            .thenThrow(new IllegalStateException("Token service unavailable"));

        List<RetrievedChunk> results = service.retrieve("Thưởng hiệu suất", manager);
        assertThat(results).hasSize(1);
        CitationDto citation = results.getFirst().citation();
        assertThat(citation.presignedUrl()).isNull();
        assertThat(citation.excerpt()).endsWith("...");
        assertThat(citation.excerpt().length()).isLessThanOrEqualTo(60);
        for (int i = 0; i < citation.excerpt().length(); i++) {
            assertThat(Character.isSurrogate(citation.excerpt().charAt(i)))
                .as("No orphaned surrogate chars at index %d", i)
                .isFalse();
        }
    }

    @Test
    void citationDtoToCitationPayloadMapsStructuredFieldsIncludingSectionHeading() throws Exception {
        UUID docId = UUID.randomUUID();
        CitationDto dto = new CitationDto(
            docId,
            null,
            "handbook.docx",
            null,
            "Chương 2 > Điều 5",
            0.9123d,
            "Nhân viên được nghỉ 12 ngày phép.",
            "http://localhost:9000/documind-documents/handbook.docx?sig=1"
        );
        CitationPayload payload = dto.toCitationPayload();
        assertThat(payload).isEqualTo(new CitationPayload(
            docId,
            null,
            "handbook.docx",
            null,
            "Chương 2 > Điều 5",
            0.9123d,
            "Nhân viên được nghỉ 12 ngày phép."
        ));
        assertThat(payload.sectionHeading()).isEqualTo("Chương 2 > Điều 5");
        ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        String json = mapper.writeValueAsString(payload);
        assertThat(json)
            .contains("\"sectionHeading\":\"Chương 2 > Điều 5\"")
            .doesNotContain("presignedUrl");

        // Versioned round-trip & legacy JSON without docVersion deserialization
        CitationDto versionedDto = new CitationDto(
            docId, 3, "handbook.docx", null, "Chương 2 > Điều 5", 0.9123d, "Trích đoạn v3.", "http://localhost:8081/content"
        );
        CitationPayload versionedPayload = versionedDto.toCitationPayload();
        assertThat(versionedPayload.docVersion()).isEqualTo(3);
        String versionedJson = mapper.writeValueAsString(versionedPayload);
        assertThat(versionedJson).contains("\"docVersion\":3");
        assertThat(mapper.readValue(versionedJson, CitationPayload.class)).isEqualTo(versionedPayload);

        String legacyJsonWithoutVersion = """
            {"documentId":"%s","fileName":"old.pdf","pageNumber":2,"similarityScore":0.85,"excerpt":"Old text"}
            """.formatted(docId);
        CitationPayload legacyParsed = mapper.readValue(legacyJsonWithoutVersion, CitationPayload.class);
        assertThat(legacyParsed.documentId()).isEqualTo(docId);
        assertThat(legacyParsed.docVersion()).isNull();
    }

    @Test
    void handlesTypedMetadataDistanceScoreFallbackSurrogateExcerptMissingParentAndInvalidInputs() {
        CallerContext manager = new CallerContext(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER, "127.0.0.1");
        setJwtPrincipal(USER_ID, HR_DEPT_ID, Role.DEPARTMENT_MANAGER);

        UUID validDocId = UUID.randomUUID();
        UUID missingParentDocId = UUID.randomUUID();

        // Typed UUID / AccessLevel / String numbers / DISTANCE fallback + surrogate emoji truncation
        Map<String, Object> typedMeta = new LinkedHashMap<>();
        typedMeta.put(ChunkMetadataKeys.DOCUMENT_ID, validDocId);
        typedMeta.put(ChunkMetadataKeys.DEPARTMENT_ID, HR_DEPT_ID);
        typedMeta.put(ChunkMetadataKeys.ACCESS_LEVEL, AccessLevel.CONFIDENTIAL);
        typedMeta.put(ChunkMetadataKeys.DOC_VERSION, "2");
        typedMeta.put(ChunkMetadataKeys.CHUNK_INDEX, "-3");
        typedMeta.put(ChunkMetadataKeys.PAGE_NUMBER, "0");
        typedMeta.put(ChunkMetadataKeys.SECTION_HEADING, "   ");
        typedMeta.put(org.springframework.ai.document.DocumentMetadata.DISTANCE.value(), 0.25d);
        String longEmojiBody = "Chínhsáchbảomật".repeat(25) + "\uD83D\uDE00".repeat(200) + " cuốivăn bản";
        Document typedDistanceHit = Document.builder().id("typed-1").text(longEmojiBody).metadata(typedMeta).build();

        // Invalid UUID + non-numeric doc_version -> skipped cleanly
        Map<String, Object> badUuidMeta = new LinkedHashMap<>();
        badUuidMeta.put(ChunkMetadataKeys.DOCUMENT_ID, "not-a-uuid");
        badUuidMeta.put(ChunkMetadataKeys.DEPARTMENT_ID, HR_DEPT_ID.toString());
        badUuidMeta.put(ChunkMetadataKeys.ACCESS_LEVEL, "DEPARTMENT");
        badUuidMeta.put(ChunkMetadataKeys.DOC_VERSION, "invalid-ver");
        Document invalidIdHit = Document.builder().id("bad-1").text("ignored").metadata(badUuidMeta).score(0.95d).build();

        // Missing distance & NaN score -> 0.0d similarity (< threshold -> dropped)
        Document nanHit = chunk(UUID.randomUUID(), HR_DEPT_ID, AccessLevel.DEPARTMENT, "f.txt", 1, 0, null, null, Double.NaN, "body");

        // Valid chunk whose parent row was deleted -> skipped cleanly
        Document orphanChunk = chunk(
            missingParentDocId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "gone.pdf", 1, 0, 1, null, 0.88d, "Gone"
        );

        when(vectorStore.similaritySearch(any(SearchRequest.class)))
            .thenReturn(java.util.Arrays.asList(null, invalidIdHit, nanHit, orphanChunk, typedDistanceHit));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(validDocId, HR_DEPT_ID, AccessLevel.CONFIDENTIAL, DocumentStatus.COMPLETED, 2, "secret.pdf", "departments/hr/1/v2/secret.pdf")
        ));
        when(previewTokenService.issuePreviewUrl(validDocId, 2, manager))
            .thenReturn(new DocumentPreviewTokenService.IssuedPreviewUrl(
                "http://localhost:8081/preview", "tok", OffsetDateTime.now(ZoneOffset.UTC).plusMinutes(5)
            ));

        assertThatThrownBy(() -> retrievalService.retrieve("   ", manager))
            .isInstanceOf(com.documind.exception.InvalidChatRequestException.class);
        assertThatThrownBy(() -> VectorRetrievalService.normalizeQuery(null))
            .isInstanceOf(com.documind.exception.InvalidChatRequestException.class);

        List<RetrievedChunk> hits = retrievalService.retrieve("Quy định bảo mật?", manager);
        assertThat(hits).hasSize(1);
        assertThat(hits.getFirst().citation().pageNumber()).isNull();
        assertThat(hits.getFirst().citation().sectionHeading()).isNull();
        assertThat(hits.getFirst().citation().similarityScore()).isEqualTo(0.75d);
        assertThat(hits.getFirst().citation().excerpt()).endsWith("...");
    }

    @Test
    void hybridPropertiesDefaultsAndBoundsValidation() {
        RagProperties defaults = RagProperties.defaults();
        assertThat(defaults.retrieval().hybrid().enabled()).isTrue();
        assertThat(defaults.retrieval().hybrid().rrfK()).isEqualTo(60);
        assertThat(defaults.retrieval().hybrid().ftsCandidateMultiplier()).isEqualTo(2);
        assertThat(defaults.retrieval().hybrid().rescueVectorThreshold()).isEqualTo(0.50d);
        assertThat(defaults.retrieval().hybrid().rescueMinMatchedTerms()).isEqualTo(5);
        assertThat(defaults.retrieval().hybrid().rescueMinTermCoverage()).isEqualTo(0.65d);
        assertThat(defaults.retrieval().ftsCandidateFetchLimit()).isEqualTo(20);

        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 0, 2, 0.50d, 3, 0.40d))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 1001, 2, 0.50d, 3, 0.40d))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 60, 0, 0.50d, 3, 0.40d))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 60, 6, 0.50d, 3, 0.40d))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 60, 2, -0.01d, 3, 0.40d))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 60, 2, Double.NaN, 3, 0.40d))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 60, 2, 0.50d, 0, 0.40d))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 60, 2, 0.50d, 21, 0.40d))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RagProperties.HybridProperties(true, 60, 2, 0.50d, 3, 1.01d))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void hybridTripleGateAdmitsExactCodeFtsRescueAndComputesRrfOrder() {
        DocumentChunkFtsRepository ftsRepo = mock(DocumentChunkFtsRepository.class);
        VectorRetrievalService hybridService = new VectorRetrievalService(
            providerOf(vectorStore),
            providerOf(documentRepository),
            previewTokenService,
            rbacVectorFilterFactory,
            properties,
            providerOf(ftsRepo)
        );
        CallerContext itEmployee = new CallerContext(USER_ID, IT_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setJwtPrincipal(USER_ID, IT_DEPT_ID, Role.STANDARD_EMPLOYEE);

        UUID docExactId = UUID.randomUUID();
        UUID docBothId = UUID.randomUUID();
        UUID docRescueFailId = UUID.randomUUID();

        // Vector hits: docBoth (0.53 -> needs Gate 3 rescue), docRescueFail (0.54 -> <3 matched terms so rejected)
        Document bothVec = chunk(
            docBothId, IT_DEPT_ID, AccessLevel.DEPARTMENT, "sop-it.pdf", 1, 0, 2, "SOP-IT-2026", 0.53d,
            "Quy trình SOP-IT-2026 xử lý sự cố máy chủ nội bộ khẩn cấp."
        );
        Document rescueFailVec = chunk(
            docRescueFailId, IT_DEPT_ID, AccessLevel.DEPARTMENT, "other.pdf", 1, 0, 1, null, 0.54d,
            "Chỉ khớp một phần rất nhỏ."
        );
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(rescueFailVec, bothVec));

        // FTS hits: docBoth ranked #1 (structuredCode + 4 terms), docExact ranked #2 (pure FTS structuredCode, absent from vector!)
        FtsChunkHit bothFts = new FtsChunkHit(
            bothVec.getId(), docBothId, IT_DEPT_ID, AccessLevel.DEPARTMENT, 1, 0, 2, "SOP-IT-2026",
            bothVec.getText(), 0.90d, true, false, 4
        );
        FtsChunkHit exactOnlyFts = new FtsChunkHit(
            UUID.randomUUID().toString(), docExactId, IT_DEPT_ID, AccessLevel.PUBLIC, 1, 1, 4, null,
            "Phụ lục SOP-IT-2026 quy định thời hạn xử lý sự cố 4 giờ.", 0.50d, true, false, 2
        );
        FtsChunkHit rescueFailFts = new FtsChunkHit(
            rescueFailVec.getId(), docRescueFailId, IT_DEPT_ID, AccessLevel.DEPARTMENT, 1, 0, 1, null,
            rescueFailVec.getText(), 0.20d, false, false, 2
        );
        when(ftsRepo.search(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.eq(20)))
            .thenReturn(List.of(bothFts, exactOnlyFts, rescueFailFts));

        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(docBothId, IT_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 1, "sop-it.pdf", "departments/it/1/v1/sop-it.pdf"),
            docEntity(docExactId, IT_DEPT_ID, AccessLevel.PUBLIC, DocumentStatus.COMPLETED, 1, "appendix.pdf", "departments/it/2/v1/appendix.pdf")
        ));

        List<RetrievedChunk> hits = hybridService.retrieve("Quy trình SOP-IT-2026 xử lý sự cố máy chủ nội bộ?", itEmployee);

        ArgumentCaptor<SearchRequest> vecCaptor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(vectorStore).similaritySearch(vecCaptor.capture());
        assertThat(vecCaptor.getValue().getSimilarityThreshold()).isEqualTo(0.50d);

        assertThat(hits).hasSize(2);
        // docBoth appears in both branches (1/62 + 1/61) so ranks #1 ahead of exactOnly (1/62)
        assertThat(hits.get(0).documentId()).isEqualTo(docBothId);
        assertThat(hits.get(0).citation().similarityScore()).isEqualTo(0.53d);
        assertThat(hits.get(1).documentId()).isEqualTo(docExactId);
        assertThat(hits.get(1).citation().similarityScore()).isBetween(0.80d, 0.99d);
        assertThat(hits.get(1).citation().similarityScore()).isEqualTo(0.895d);
    }

    @Test
    void hybridGate3RescuesSubThresholdKeywordHitOnlyWhenCoverageAndTermCountPass() {
        DocumentChunkFtsRepository ftsRepo = mock(DocumentChunkFtsRepository.class);
        VectorRetrievalService hybridService = new VectorRetrievalService(
            providerOf(vectorStore),
            providerOf(documentRepository),
            previewTokenService,
            rbacVectorFilterFactory,
            properties,
            providerOf(ftsRepo)
        );
        CallerContext hrEmployee = new CallerContext(USER_ID, HR_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setJwtPrincipal(USER_ID, HR_DEPT_ID, Role.STANDARD_EMPLOYEE);

        UUID rescuedId = UUID.randomUUID();
        UUID lowCoverageId = UUID.randomUUID();
        Document rescuedVec = chunk(
            rescuedId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "canary.pdf", 1, 0, 1, null, 0.5259d,
            "Triển khai canary 10% lưu lượng quan sát 15 phút."
        );
        Document lowCoverageVec = chunk(
            lowCoverageId, HR_DEPT_ID, AccessLevel.DEPARTMENT, "noise.pdf", 1, 0, 1, null, 0.55d,
            "Triển khai hệ thống."
        );
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(lowCoverageVec, rescuedVec));

        // Question has 9 content terms -> threshold >=5 terms and >=65% coverage (6/9 = 0.667 >= 0.65 vs 4/9 = 0.444 < 0.65)
        FtsChunkHit rescuedFts = new FtsChunkHit(
            rescuedVec.getId(), rescuedId, HR_DEPT_ID, AccessLevel.DEPARTMENT, 1, 0, 1, null,
            rescuedVec.getText(), 0.75d, false, false, 6
        );
        FtsChunkHit lowCoverageFts = new FtsChunkHit(
            lowCoverageVec.getId(), lowCoverageId, HR_DEPT_ID, AccessLevel.DEPARTMENT, 1, 0, 1, null,
            lowCoverageVec.getText(), 0.25d, false, false, 4
        );
        when(ftsRepo.search(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.eq(20)))
            .thenReturn(List.of(rescuedFts, lowCoverageFts));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(rescuedId, HR_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 1, "canary.pdf", "departments/hr/c/v1/canary.pdf")
        ));

        List<RetrievedChunk> hits = hybridService.retrieve("triển khai canary lưu lượng quan sát 15 phút", hrEmployee);
        assertThat(hits).hasSize(1);
        assertThat(hits.getFirst().documentId()).isEqualTo(rescuedId);
    }

    @Test
    void hybridDisabledSkipsFtsRepositoryAndDropsUnauthorizedOrDriftedFtsHits(CapturedOutput output) {
        DocumentChunkFtsRepository ftsRepo = mock(DocumentChunkFtsRepository.class);
        RagProperties disabledProps = new RagProperties(
            new RagProperties.RetrievalProperties(5, 0.58d, 2, 500, new RagProperties.HybridProperties(false, 60, 2, 0.50d, 3, 0.40d)),
            RagProperties.LlmProperties.defaults()
        );
        VectorRetrievalService disabledHybridService = new VectorRetrievalService(
            providerOf(vectorStore),
            providerOf(documentRepository),
            previewTokenService,
            rbacVectorFilterFactory,
            disabledProps,
            providerOf(ftsRepo)
        );
        CallerContext salesEmployee = new CallerContext(USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setJwtPrincipal(USER_ID, SALES_DEPT_ID, Role.STANDARD_EMPLOYEE);

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        assertThat(disabledHybridService.retrieve("SOP-IT-2026 là gì?", salesEmployee)).isEmpty();
        verifyNoInteractions(ftsRepo);

        // Now test enabled hybrid dropping unauthorized/invalid/drifted FTS hits fail-closed
        VectorRetrievalService enabledHybridService = new VectorRetrievalService(
            providerOf(vectorStore),
            providerOf(documentRepository),
            previewTokenService,
            rbacVectorFilterFactory,
            properties,
            providerOf(ftsRepo)
        );
        UUID driftedDocId = UUID.randomUUID();
        FtsChunkHit invalidMeta = new FtsChunkHit("c-1", UUID.randomUUID(), null, AccessLevel.PUBLIC, 1, 0, 1, null, "secret", 0.9d, true, false, 1);
        FtsChunkHit leakedConfidential = new FtsChunkHit("c-2", UUID.randomUUID(), SALES_DEPT_ID, AccessLevel.CONFIDENTIAL, 1, 0, 1, null, "Bí mật FTS", 0.9d, true, false, 1);
        FtsChunkHit driftedFts = new FtsChunkHit("c-3", driftedDocId, SALES_DEPT_ID, AccessLevel.PUBLIC, 1, 0, 1, null, "Nội dung drift FTS", 0.9d, true, false, 1);

        when(ftsRepo.search(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.eq(20)))
            .thenReturn(List.of(invalidMeta, leakedConfidential, driftedFts));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(driftedDocId, SALES_DEPT_ID, AccessLevel.CONFIDENTIAL, DocumentStatus.COMPLETED, 1, "drift.pdf", "departments/sales/d/v1/drift.pdf")
        ));

        assertThat(enabledHybridService.retrieve("SOP-IT-2026?", salesEmployee)).isEmpty();
        assertThat(output.getOut())
            .contains("SECURITY_ALERT action=VECTOR_CHUNK_INVALID_RBAC_METADATA")
            .contains("SECURITY_ALERT action=VECTOR_RBAC_POST_FILTER_DROP reason=CHUNK_METADATA_UNAUTHORIZED")
            .contains("SECURITY_ALERT action=VECTOR_RBAC_POST_FILTER_DROP reason=PARENT_UNAUTHORIZED")
            .doesNotContain("Bí mật FTS")
            .doesNotContain("Nội dung drift FTS");
    }

    @Test
    void hybridGate2RequiresVectorFloorForScopedCodesWhileAdmittingStructuredCodesAndHandlesFtsFailure(CapturedOutput output) {
        DocumentChunkFtsRepository ftsRepo = mock(DocumentChunkFtsRepository.class);
        VectorRetrievalService hybridService = new VectorRetrievalService(
            providerOf(vectorStore),
            providerOf(documentRepository),
            previewTokenService,
            rbacVectorFilterFactory,
            properties,
            providerOf(ftsRepo)
        );
        CallerContext itEmployee = new CallerContext(USER_ID, IT_DEPT_ID, Role.STANDARD_EMPLOYEE, "127.0.0.1");
        setJwtPrincipal(USER_ID, IT_DEPT_ID, Role.STANDARD_EMPLOYEE);

        UUID docAdmittedClauseId = UUID.randomUUID();
        UUID docFtsOnlyClauseId = UUID.randomUUID();
        Document admittedClauseVec = chunk(
            docAdmittedClauseId, IT_DEPT_ID, AccessLevel.DEPARTMENT, "backup.md", 1, 0, null, null, 0.52d,
            "Điều 4.2: Máy chủ sao lưu lúc 02:00 sáng."
        );
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(admittedClauseVec));

        FtsChunkHit admittedClauseFts = new FtsChunkHit(
            admittedClauseVec.getId(), docAdmittedClauseId, IT_DEPT_ID, AccessLevel.DEPARTMENT, 1, 0, null, null,
            admittedClauseVec.getText(), 0.70d, false, true, 2
        );
        FtsChunkHit ftsOnlyClause = new FtsChunkHit(
            UUID.randomUUID().toString(), docFtsOnlyClauseId, IT_DEPT_ID, AccessLevel.DEPARTMENT, 1, 0, null, null,
            "Điều 4.2 của tài liệu khác không liên quan ngữ nghĩa.", 0.85d, false, true, 1
        );
        when(ftsRepo.search(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.eq(20)))
            .thenReturn(List.of(ftsOnlyClause, admittedClauseFts));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(docAdmittedClauseId, IT_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 1, "backup.md", "departments/it/b/v1/backup.md")
        ));

        List<RetrievedChunk> clauseResults = hybridService.retrieve("Điều 4.2 quy định sao lưu máy chủ lúc nào?", itEmployee);
        assertThat(clauseResults).hasSize(1);
        assertThat(clauseResults.getFirst().documentId()).isEqualTo(docAdmittedClauseId);

        // Term-only query with empty vector hits must skip FTS completely (R1-02)
        org.mockito.Mockito.reset(ftsRepo);
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());
        assertThat(hybridService.retrieve("chính sách nghỉ phép năm", itEmployee)).isEmpty();
        verifyNoInteractions(ftsRepo);

        // Term-only query passes vectorCandidateIds to FTS; QueryTimeoutException degrades gracefully to vector-only (R1-02, R1-03)
        UUID vecDocId = UUID.randomUUID();
        Document strongVec = chunk(
            vecDocId, IT_DEPT_ID, AccessLevel.DEPARTMENT, "policy.pdf", 1, 0, 1, null, 0.82d,
            "Chính sách nghỉ phép năm."
        );
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(strongVec));
        when(ftsRepo.search(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.eq(20)))
            .thenThrow(new org.springframework.dao.QueryTimeoutException("statement timeout"));
        when(documentRepository.findAllById(anyIterable())).thenReturn(List.of(
            docEntity(vecDocId, IT_DEPT_ID, AccessLevel.DEPARTMENT, DocumentStatus.COMPLETED, 1, "policy.pdf", "departments/it/p/v1/policy.pdf")
        ));

        String secretQuestion = "chính sách nghỉ phép năm SECRET_QUESTION_MARKER";
        List<RetrievedChunk> fallbackResults = hybridService.retrieve(secretQuestion, itEmployee);
        assertThat(fallbackResults).hasSize(1);
        assertThat(fallbackResults.getFirst().documentId()).isEqualTo(vecDocId);
        verify(ftsRepo).search(
            any(),
            org.mockito.ArgumentMatchers.eq(List.of()),
            org.mockito.ArgumentMatchers.eq(List.of()),
            any(),
            org.mockito.ArgumentMatchers.eq(List.of(UUID.fromString(strongVec.getId()))),
            org.mockito.ArgumentMatchers.eq(20)
        );
        assertThat(output.getOut())
            .contains("Hybrid FTS search failed; falling back to vector-only candidates")
            .doesNotContain("SECRET_QUESTION_MARKER");
    }

    private static void setJwtPrincipal(UUID userId, UUID departmentId, Role role) {
        CustomUserDetails principal = new CustomUserDetails(
            userId,
            departmentId,
            role.name().toLowerCase() + "@documind.ai",
            role.name(),
            role,
            "jti-" + userId,
            Instant.now().plusSeconds(900),
            null
        );
        SecurityContextHolder.getContext().setAuthentication(
            new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities())
        );
    }

    private static Document chunk(
        UUID documentId,
        UUID departmentId,
        AccessLevel accessLevel,
        String fileName,
        int docVersion,
        int chunkIndex,
        Integer pageNumber,
        String sectionHeading,
        double score,
        String text
    ) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put(ChunkMetadataKeys.DOCUMENT_ID, documentId.toString());
        metadata.put(ChunkMetadataKeys.DEPARTMENT_ID, departmentId.toString());
        metadata.put(ChunkMetadataKeys.ACCESS_LEVEL, accessLevel.name());
        metadata.put(ChunkMetadataKeys.FILE_NAME, fileName);
        metadata.put(ChunkMetadataKeys.DOC_VERSION, docVersion);
        metadata.put(ChunkMetadataKeys.CHUNK_INDEX, chunkIndex);
        if (pageNumber != null) {
            metadata.put(ChunkMetadataKeys.PAGE_NUMBER, pageNumber);
        }
        if (sectionHeading != null) {
            metadata.put(ChunkMetadataKeys.SECTION_HEADING, sectionHeading);
        }
        return Document.builder()
            .id(UUID.randomUUID().toString())
            .text(text)
            .metadata(metadata)
            .score(score)
            .build();
    }

    private static DocumentEntity docEntity(
        UUID id,
        UUID departmentId,
        AccessLevel accessLevel,
        DocumentStatus status,
        int currentVersion,
        String originalName,
        String storageKey
    ) {
        DepartmentEntity dept = new DepartmentEntity();
        dept.setId(departmentId);
        DocumentEntity entity = new DocumentEntity();
        entity.setId(id);
        entity.setDepartment(dept);
        entity.setAccessLevel(accessLevel);
        entity.setStatus(status);
        entity.setCurrentVersion(currentVersion);
        entity.setOriginalName(originalName);
        entity.setStorageKey(storageKey);
        return entity;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T bean) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(bean);
        when(provider.getIfAvailable()).thenReturn(bean);
        return provider;
    }
}
