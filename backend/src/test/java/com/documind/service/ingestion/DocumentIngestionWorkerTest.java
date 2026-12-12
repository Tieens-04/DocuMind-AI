package com.documind.service.ingestion;

import com.documind.domain.entity.DocumentEntity;
import com.documind.domain.enums.AccessLevel;
import com.documind.domain.enums.DocumentStatus;
import com.documind.domain.event.DocumentUploadedEvent;
import com.documind.exception.DocumentExtractionErrorCode;
import com.documind.exception.DocumentExtractionException;
import com.documind.infrastructure.vector.DocumentChunkVectorRepository;
import com.documind.repository.DepartmentRepository;
import com.documind.repository.DocumentRepository;
import com.documind.service.rag.RagCacheService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.ai.document.Document;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DocumentIngestionWorkerTest {

    private static IngestionProperties workerProperties(int batchSize) {
        return new IngestionProperties(
            IngestionProperties.ExtractionProperties.defaults(),
            IngestionProperties.ChunkingProperties.defaults(),
            new IngestionProperties.WorkerProperties(
                true,
                batchSize,
                10,
                3,
                Duration.ofMillis(10),
                2.0d,
                Duration.ofMillis(50)
            )
        );
    }

    private static DocumentUploadedEvent sampleEvent(UUID docId, UUID deptId, AccessLevel accessLevel) {
        return new DocumentUploadedEvent(
            docId,
            deptId,
            "departments/" + deptId + "/" + docId + "/v1/policy.txt",
            "policy.txt",
            "txt",
            accessLevel,
            1
        );
    }

    private static DocumentIngestionContext sampleContext(DocumentUploadedEvent event) {
        return DocumentIngestionContext.from(event);
    }

    private static List<Document> generateChunks(int count) {
        List<Document> chunks = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            chunks.add(new Document(UUID.randomUUID().toString(), "Chunk " + i, Map.of("chunk_index", i)));
        }
        return chunks;
    }

    @Test
    void slices120ChunksIntoBatchesOf50_50_20AndMarksCompleted() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentUploadedEvent event = sampleEvent(docId, deptId, AccessLevel.DEPARTMENT);
        DocumentIngestionContext ctx = sampleContext(event);

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        List<ExtractedSegment> segments = List.of(new ExtractedSegment("Nội dung quy chế", null, "Chương 1"));
        List<Document> allChunks = generateChunks(120);

        when(stateService.tryStartProcessing(docId, 1)).thenReturn(Optional.of(ctx));
        when(batchService.extractWithRetry(ctx)).thenReturn(segments);
        when(chunkingService.chunk(ctx, segments)).thenReturn(allChunks);
        when(stateService.isActiveProcessingVersion(docId, 1)).thenReturn(true);
        when(stateService.markCompleted(ctx, 120)).thenReturn(true);

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            workerProperties(50)
        );
        worker.onDocumentUploaded(event);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Document>> batchCaptor = ArgumentCaptor.forClass(List.class);
        InOrder order = inOrder(stateService, batchService, chunkingService);
        order.verify(stateService).tryStartProcessing(docId, 1);
        order.verify(batchService).extractWithRetry(ctx);
        order.verify(chunkingService).chunk(ctx, segments);
        order.verify(stateService).isActiveProcessingVersion(docId, 1);
        order.verify(batchService).embedAndStoreBatch(batchCaptor.capture());
        order.verify(stateService).isActiveProcessingVersion(docId, 1);
        order.verify(batchService).embedAndStoreBatch(batchCaptor.capture());
        order.verify(stateService).isActiveProcessingVersion(docId, 1);
        order.verify(batchService).embedAndStoreBatch(batchCaptor.capture());
        order.verify(stateService).markCompleted(ctx, 120);

        List<List<Document>> batches = batchCaptor.getAllValues();
        assertThat(batches).hasSize(3);
        assertThat(batches.get(0)).hasSize(50);
        assertThat(batches.get(1)).hasSize(50);
        assertThat(batches.get(2)).hasSize(20);
        assertThat(batches.get(0).getFirst().getText()).isEqualTo("Chunk 0");
        assertThat(batches.get(1).getFirst().getText()).isEqualTo("Chunk 50");
        assertThat(batches.get(2).getLast().getText()).isEqualTo("Chunk 119");
        verify(stateService, never()).markFailed(any(), anyInt(), anyString());
    }

    @Test
    void skipsDuplicateStaleOrNullEventsWithoutExtractingOrEmbedding() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentUploadedEvent event = sampleEvent(docId, deptId, AccessLevel.PUBLIC);

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        when(stateService.tryStartProcessing(docId, 1)).thenReturn(Optional.empty());

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            workerProperties(50)
        );
        worker.onDocumentUploaded(null);
        worker.onDocumentUploaded(event);

        verify(stateService, times(1)).tryStartProcessing(docId, 1);
        verifyNoInteractions(batchService, chunkingService);
        verify(stateService, never()).markCompleted(any(), anyInt());
        verify(stateService, never()).markFailed(any(), anyInt(), anyString());
    }

    @Test
    void marksFailedWithFormattedErrorOnDeterministicExtractionFailure() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentUploadedEvent event = sampleEvent(docId, deptId, AccessLevel.DEPARTMENT);
        DocumentIngestionContext ctx = sampleContext(event);

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        when(stateService.tryStartProcessing(docId, 1)).thenReturn(Optional.of(ctx));
        when(batchService.extractWithRetry(ctx)).thenThrow(
            new DocumentExtractionException(DocumentExtractionErrorCode.EMPTY_DOCUMENT, "Uploaded text document is blank")
        );
        when(stateService.markFailed(eq(docId), eq(1), anyString())).thenReturn(true);

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            workerProperties(50)
        );
        worker.onDocumentUploaded(event);

        ArgumentCaptor<String> errorCaptor = ArgumentCaptor.forClass(String.class);
        verify(stateService).markFailed(eq(docId), eq(1), errorCaptor.capture());
        assertThat(errorCaptor.getValue())
            .startsWith("[EMPTY_DOCUMENT] ")
            .contains("Uploaded text document is blank");
        verifyNoInteractions(chunkingService);
        verify(batchService, never()).embedAndStoreBatch(any());
        verify(stateService, never()).markCompleted(any(), anyInt());
    }

    @Test
    void stopsBeforeThirdBatchAndMarksFailedWhenSecondBatchExhaustsRetries() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentUploadedEvent event = sampleEvent(docId, deptId, AccessLevel.DEPARTMENT);
        DocumentIngestionContext ctx = sampleContext(event);

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        List<ExtractedSegment> segments = List.of(new ExtractedSegment("Nội dung", null, "Mục 1"));
        List<Document> allChunks = generateChunks(120);

        when(stateService.tryStartProcessing(docId, 1)).thenReturn(Optional.of(ctx));
        when(batchService.extractWithRetry(ctx)).thenReturn(segments);
        when(chunkingService.chunk(ctx, segments)).thenReturn(allChunks);
        when(stateService.isActiveProcessingVersion(docId, 1)).thenReturn(true);
        doNothing()
            .doThrow(new TransientAiException("Ollama offline"))
            .when(batchService)
            .embedAndStoreBatch(any());
        when(stateService.markFailed(eq(docId), eq(1), anyString())).thenReturn(true);

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            workerProperties(50)
        );
        worker.onDocumentUploaded(event);

        verify(batchService, times(2)).embedAndStoreBatch(any());
        verify(stateService).markFailed(docId, 1, "[EMBEDDING_ERROR] Failed to generate vector embeddings for document chunks.");
        verify(stateService, never()).markCompleted(any(), anyInt());
    }

    @Test
    void abortsGracefullyWhenDocumentDeletedMidIngestionBeforeNextBatchOrDuringInsert() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentUploadedEvent event = sampleEvent(docId, deptId, AccessLevel.DEPARTMENT);
        DocumentIngestionContext ctx = sampleContext(event);

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        List<ExtractedSegment> segments = List.of(new ExtractedSegment("Nội dung", null, null));
        List<Document> allChunks = generateChunks(75);

        when(stateService.tryStartProcessing(docId, 1)).thenReturn(Optional.of(ctx));
        when(batchService.extractWithRetry(ctx)).thenReturn(segments);
        when(chunkingService.chunk(ctx, segments)).thenReturn(allChunks);
        when(stateService.isActiveProcessingVersion(docId, 1))
            .thenReturn(true)
            .thenReturn(false);

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            workerProperties(50)
        );
        assertThatCode(() -> worker.onDocumentUploaded(event)).doesNotThrowAnyException();

        verify(batchService, times(1)).embedAndStoreBatch(any());
        verify(stateService).purgeVersionChunks(docId, 1);
        verify(stateService, never()).markCompleted(any(), anyInt());
        verify(stateService, never()).markFailed(any(), anyInt(), anyString());

        // Concurrent delete hitting FK violation during batch insert exits silently when markFailed updates 0 rows
        DocumentIngestionStateService fkStateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService fkBatchService = mock(ChunkBatchEmbeddingService.class);
        when(fkStateService.tryStartProcessing(docId, 1)).thenReturn(Optional.of(ctx));
        when(fkBatchService.extractWithRetry(ctx)).thenReturn(segments);
        when(fkStateService.isActiveProcessingVersion(docId, 1)).thenReturn(true);
        doThrow(new DataIntegrityViolationException("23503 parent deleted"))
            .when(fkBatchService)
            .embedAndStoreBatch(any());
        when(fkStateService.markFailed(eq(docId), eq(1), anyString())).thenReturn(false);

        DocumentIngestionWorker fkWorker = new DocumentIngestionWorker(
            fkStateService,
            fkBatchService,
            chunkingService,
            workerProperties(50)
        );
        assertThatCode(() -> fkWorker.onDocumentUploaded(event)).doesNotThrowAnyException();
        verify(fkStateService).markFailed(eq(docId), eq(1), anyString());
    }

    @Test
    void stateServiceManagesTransactionsChunkCleanupAndScopeAwareCacheVersionBump() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentRepository docRepo = mock(DocumentRepository.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        DocumentChunkVectorRepository chunkRepo = mock(DocumentChunkVectorRepository.class);
        TransactionTemplate txTemplate = new TransactionTemplate(new NoOpTransactionManager());

        DocumentIngestionStateService stateService = new DocumentIngestionStateService(
            docRepo,
            deptRepo,
            chunkRepo,
            txTemplate
        );

        DocumentEntity entity = new DocumentEntity();
        entity.setId(docId);
        entity.setStorageKey("departments/" + deptId + "/" + docId + "/v1/doc.md");
        entity.setOriginalName("doc.md");
        entity.setFileExtension("md");
        entity.setAccessLevel(AccessLevel.PUBLIC);
        entity.setStatus(DocumentStatus.PROCESSING);
        entity.setCurrentVersion(1);
        var dept = new com.documind.domain.entity.DepartmentEntity();
        dept.setId(deptId);
        entity.setDepartment(dept);

        when(docRepo.tryMarkProcessing(docId, 1)).thenReturn(1);
        when(docRepo.findById(docId)).thenReturn(Optional.of(entity));
        Optional<DocumentIngestionContext> started = stateService.tryStartProcessing(docId, 1);
        assertThat(started).isPresent();
        verify(chunkRepo).deleteByDocumentIdAndVersion(docId, 1);

        DocumentIngestionContext ctx = started.get();
        when(docRepo.markCompleted(docId, 1, 12)).thenReturn(1);
        assertThat(stateService.markCompleted(ctx, 12)).isTrue();
        InOrder completedOrder = inOrder(docRepo, chunkRepo, deptRepo);
        completedOrder.verify(docRepo).markCompleted(docId, 1, 12);
        completedOrder.verify(chunkRepo).deleteByDocumentIdAndVersionFromIndex(docId, 1, 12);
        completedOrder.verify(deptRepo).incrementAllCacheVersions();

        entity.setAccessLevel(AccessLevel.DEPARTMENT);
        assertThat(stateService.markCompleted(ctx, 12)).isTrue();
        verify(deptRepo).incrementCacheVersion(deptId);

        assertThat(stateService.markFailed(docId, 1, "[EMPTY_DOCUMENT] blank")).isFalse();
        InOrder failedOrder = inOrder(docRepo, chunkRepo);
        failedOrder.verify(docRepo).markFailed(docId, 1, "[EMPTY_DOCUMENT] blank");
        failedOrder.verify(chunkRepo).deleteByDocumentIdAndVersion(docId, 1);
    }

    @Test
    void marksFailedAndRethrowsWhenJvmErrorOccursAfterClaimingDocument() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentUploadedEvent event = sampleEvent(docId, deptId, AccessLevel.DEPARTMENT);
        DocumentIngestionContext ctx = sampleContext(event);

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        when(stateService.tryStartProcessing(docId, 1)).thenReturn(Optional.of(ctx));
        when(batchService.extractWithRetry(ctx)).thenThrow(new StackOverflowError("deep pdf object graph"));
        when(stateService.markFailed(eq(docId), eq(1), anyString())).thenReturn(true);

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            workerProperties(50)
        );

        assertThatThrownBy(() -> worker.onDocumentUploaded(event))
            .isInstanceOf(StackOverflowError.class);

        verify(stateService).markFailed(
            docId,
            1,
            "[INGESTION_ERROR] Unexpected error while processing document."
        );
        verify(stateService, never()).markCompleted(any(), anyInt());
    }

    @Test
    void leavesDocumentUnchangedAndRestoresInterruptFlagWhenInterruptedWaitingForPermit() throws Exception {
        IngestionProperties singlePermitProps = new IngestionProperties(
            IngestionProperties.ExtractionProperties.defaults(),
            IngestionProperties.ChunkingProperties.defaults(),
            new IngestionProperties.WorkerProperties(
                true,
                1,
                50,
                10,
                3,
                Duration.ofMillis(10),
                2.0d,
                Duration.ofMillis(50),
                Duration.ofMinutes(15)
            )
        );

        UUID docId1 = UUID.randomUUID();
        UUID docId2 = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentUploadedEvent event1 = sampleEvent(docId1, deptId, AccessLevel.DEPARTMENT);
        DocumentUploadedEvent event2 = sampleEvent(docId2, deptId, AccessLevel.DEPARTMENT);
        DocumentIngestionContext ctx1 = sampleContext(event1);

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        CountDownLatch permitHeld = new CountDownLatch(1);
        CountDownLatch releaseGate = new CountDownLatch(1);
        List<ExtractedSegment> segments = List.of(new ExtractedSegment("Nội dung", null, null));
        List<Document> chunks = generateChunks(2);

        when(stateService.tryStartProcessing(docId1, 1)).thenReturn(Optional.of(ctx1));
        when(batchService.extractWithRetry(ctx1)).thenAnswer(inv -> {
            permitHeld.countDown();
            assertThat(releaseGate.await(5, TimeUnit.SECONDS)).isTrue();
            return segments;
        });
        when(chunkingService.chunk(ctx1, segments)).thenReturn(chunks);
        when(stateService.isActiveProcessingVersion(docId1, 1)).thenReturn(true);
        when(stateService.markCompleted(ctx1, 2)).thenReturn(true);

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            singlePermitProps
        );

        Thread holderThread = new Thread(() -> worker.onDocumentUploaded(event1), "permit-holder");
        holderThread.start();
        assertThat(permitHeld.await(3, TimeUnit.SECONDS)).isTrue();

        AtomicBoolean interruptedAfterReturn = new AtomicBoolean(false);
        Thread queuedThread = new Thread(() -> {
            worker.onDocumentUploaded(event2);
            interruptedAfterReturn.set(Thread.currentThread().isInterrupted());
        }, "queued-worker");
        queuedThread.start();

        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < deadline
            && (worker.activeWorkerCount() < 2 || queuedThread.getState() != Thread.State.WAITING)) {
            Thread.sleep(10L);
        }
        assertThat(worker.activeWorkerCount()).isEqualTo(2);
        assertThat(queuedThread.getState()).isEqualTo(Thread.State.WAITING);

        queuedThread.interrupt();
        queuedThread.join(5_000L);

        assertThat(queuedThread.isAlive()).isFalse();
        assertThat(interruptedAfterReturn.get()).isTrue();
        verify(stateService, never()).tryStartProcessing(docId2, 1);
        verify(stateService, never()).markFailed(any(), anyInt(), anyString());

        releaseGate.countDown();
        holderThread.join(5_000L);
        assertThat(holderThread.isAlive()).isFalse();
        assertThat(worker.activeWorkerCount()).isZero();
    }

    @Test
    void leavesDocumentUnchangedWhenClaimFailsBeforeProcessingStarts() {
        UUID docId1 = UUID.randomUUID();
        UUID docId2 = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentUploadedEvent event1 = sampleEvent(docId1, deptId, AccessLevel.DEPARTMENT);
        DocumentUploadedEvent event2 = sampleEvent(docId2, deptId, AccessLevel.DEPARTMENT);

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        when(stateService.tryStartProcessing(docId1, 1))
            .thenThrow(new RuntimeException("transient DB pool exhaustion"));
        when(stateService.tryStartProcessing(docId2, 1))
            .thenThrow(new AssertionError("pre-claim jvm error"));

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            workerProperties(50)
        );

        assertThatCode(() -> worker.onDocumentUploaded(event1)).doesNotThrowAnyException();
        verify(stateService, never()).markFailed(any(), anyInt(), anyString());
        verify(stateService, never()).markCompleted(any(), anyInt());
        verifyNoInteractions(batchService, chunkingService);
        assertThat(worker.activeWorkerCount()).isZero();

        assertThatThrownBy(() -> worker.onDocumentUploaded(event2))
            .isInstanceOf(AssertionError.class);
        verify(stateService, never()).markFailed(any(), anyInt(), anyString());
        assertThat(worker.activeWorkerCount()).isZero();
    }

    @Test
    void capsConcurrentDocumentAdmissionsWithSemaphoreAndCompletesQueuedUploads() throws Exception {
        IngestionProperties boundedProps = new IngestionProperties(
            IngestionProperties.ExtractionProperties.defaults(),
            IngestionProperties.ChunkingProperties.defaults(),
            new IngestionProperties.WorkerProperties(
                true,
                2,
                50,
                10,
                3,
                Duration.ofMillis(10),
                2.0d,
                Duration.ofMillis(50),
                Duration.ofMinutes(15)
            )
        );

        DocumentIngestionStateService stateService = mock(DocumentIngestionStateService.class);
        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);

        AtomicInteger activeExtractions = new AtomicInteger();
        AtomicInteger peakExtractions = new AtomicInteger();
        CountDownLatch twoEntered = new CountDownLatch(2);
        CountDownLatch releaseGate = new CountDownLatch(1);

        List<ExtractedSegment> segments = List.of(new ExtractedSegment("Nội dung", null, null));
        List<Document> chunks = generateChunks(5);

        when(stateService.tryStartProcessing(any(), eq(1))).thenAnswer(inv -> {
            UUID id = inv.getArgument(0);
            return Optional.of(new DocumentIngestionContext(
                id,
                UUID.randomUUID(),
                "departments/it/" + id + "/v1/doc.txt",
                "doc.txt",
                "txt",
                AccessLevel.DEPARTMENT,
                1
            ));
        });
        when(batchService.extractWithRetry(any())).thenAnswer(inv -> {
            int current = activeExtractions.incrementAndGet();
            peakExtractions.accumulateAndGet(current, Math::max);
            twoEntered.countDown();
            try {
                assertThat(releaseGate.await(5, TimeUnit.SECONDS)).isTrue();
                return segments;
            } finally {
                activeExtractions.decrementAndGet();
            }
        });
        when(chunkingService.chunk(any(), eq(segments))).thenReturn(chunks);
        when(stateService.isActiveProcessingVersion(any(), eq(1))).thenReturn(true);
        when(stateService.markCompleted(any(), eq(5))).thenReturn(true);

        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            stateService,
            batchService,
            chunkingService,
            boundedProps
        );

        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                DocumentUploadedEvent event = sampleEvent(UUID.randomUUID(), UUID.randomUUID(), AccessLevel.DEPARTMENT);
                futures.add(executor.submit(() -> worker.onDocumentUploaded(event)));
            }
            assertThat(twoEntered.await(3, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(40L);
            assertThat(peakExtractions.get()).isEqualTo(2);

            releaseGate.countDown();
            for (Future<?> future : futures) {
                future.get(5, TimeUnit.SECONDS);
            }
        }

        assertThat(peakExtractions.get()).isEqualTo(2);
        assertThat(worker.activeWorkerCount()).isZero();
        verify(stateService, times(6)).markCompleted(any(), eq(5));
    }

    @Test
    void recoversStaleProcessingAsInterruptedFailedAndRedrivesStalePendingOnVirtualThreads() throws Exception {
        UUID staleProcessingId = UUID.randomUUID();
        UUID stalePendingId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        OffsetDateTime cutoff = OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(15);

        DocumentRepository docRepo = mock(DocumentRepository.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        DocumentChunkVectorRepository chunkRepo = mock(DocumentChunkVectorRepository.class);
        TransactionTemplate txTemplate = new TransactionTemplate(new NoOpTransactionManager());

        DocumentEntity staleProc = new DocumentEntity();
        staleProc.setId(staleProcessingId);
        staleProc.setCurrentVersion(2);
        staleProc.setStatus(DocumentStatus.PROCESSING);

        var dept = new com.documind.domain.entity.DepartmentEntity();
        dept.setId(deptId);

        DocumentEntity stalePend = new DocumentEntity();
        stalePend.setId(stalePendingId);
        stalePend.setDepartment(dept);
        stalePend.setStorageKey("departments/" + deptId + "/" + stalePendingId + "/v1/pending.md");
        stalePend.setOriginalName("pending.md");
        stalePend.setFileExtension("md");
        stalePend.setAccessLevel(AccessLevel.DEPARTMENT);
        stalePend.setCurrentVersion(1);
        stalePend.setStatus(DocumentStatus.PENDING);

        when(docRepo.findStaleProcessingBefore(cutoff)).thenReturn(List.of(staleProc));
        when(docRepo.markStaleProcessingFailed(
            staleProcessingId,
            2,
            cutoff,
            IngestionFailureFormatter.INTERRUPTED_ERROR_MESSAGE
        )).thenReturn(1);
        when(docRepo.findStalePendingBefore(cutoff)).thenReturn(List.of(stalePend));

        DocumentIngestionStateService realStateService = new DocumentIngestionStateService(
            docRepo,
            deptRepo,
            chunkRepo,
            txTemplate
        );

        CountDownLatch redrivenLatch = new CountDownLatch(1);
        when(docRepo.tryMarkProcessing(stalePendingId, 1)).thenAnswer(inv -> {
            redrivenLatch.countDown();
            return 0;
        });

        ChunkBatchEmbeddingService batchService = mock(ChunkBatchEmbeddingService.class);
        SmartChunkingService chunkingService = mock(SmartChunkingService.class);
        DocumentIngestionWorker worker = new DocumentIngestionWorker(
            realStateService,
            batchService,
            chunkingService,
            workerProperties(50)
        );

        DocumentIngestionStateService.RecoverySummary summary = worker.recoverStaleDocuments(cutoff);
        assertThat(summary.failedProcessingCount()).isEqualTo(1);
        assertThat(summary.pendingEventsToRedrive()).hasSize(1);

        InOrder recoveryOrder = inOrder(docRepo, chunkRepo);
        recoveryOrder.verify(docRepo).markStaleProcessingFailed(
            staleProcessingId,
            2,
            cutoff,
            IngestionFailureFormatter.INTERRUPTED_ERROR_MESSAGE
        );
        recoveryOrder.verify(chunkRepo).deleteByDocumentIdAndVersion(staleProcessingId, 2);
        recoveryOrder.verify(chunkRepo).deleteByDocumentIdAndVersionLessThan(staleProcessingId, 2);

        assertThat(redrivenLatch.await(3, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void markFailedPurgesPriorVersionsWhenActiveVersionFailsButNotWhenSuperseded() {
        UUID docId = UUID.randomUUID();
        DocumentRepository docRepo = mock(DocumentRepository.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        DocumentChunkVectorRepository chunkRepo = mock(DocumentChunkVectorRepository.class);
        TransactionTemplate txTemplate = new TransactionTemplate(new NoOpTransactionManager());

        DocumentIngestionStateService stateService = new DocumentIngestionStateService(
            docRepo,
            deptRepo,
            chunkRepo,
            txTemplate
        );

        // Active v2 fails -> purges partial v2 chunks AND obsolete v1 chunks (< 2)
        when(docRepo.markFailed(docId, 2, "[EMPTY_DOCUMENT] blank")).thenReturn(1);
        assertThat(stateService.markFailed(docId, 2, "[EMPTY_DOCUMENT] blank")).isTrue();
        verify(chunkRepo).deleteByDocumentIdAndVersion(docId, 2);
        verify(chunkRepo).deleteByDocumentIdAndVersionLessThan(docId, 2);

        // Superseded v2 worker fails after v3 already claimed row (updated == 0) -> only cleans v2 partial chunks, never < 2
        UUID supersededDocId = UUID.randomUUID();
        when(docRepo.markFailed(supersededDocId, 2, "[EMBEDDING_ERROR] transient")).thenReturn(0);
        assertThat(stateService.markFailed(supersededDocId, 2, "[EMBEDDING_ERROR] transient")).isFalse();
        verify(chunkRepo).deleteByDocumentIdAndVersion(supersededDocId, 2);
        verify(chunkRepo, never()).deleteByDocumentIdAndVersionLessThan(supersededDocId, 2);
    }

    @Test
    void markCompletedPurgesPriorVersionsAndScheduledRecoveryIsConfigured() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentRepository docRepo = mock(DocumentRepository.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        DocumentChunkVectorRepository chunkRepo = mock(DocumentChunkVectorRepository.class);
        TransactionTemplate txTemplate = new TransactionTemplate(new NoOpTransactionManager());

        DocumentIngestionStateService stateService = new DocumentIngestionStateService(
            docRepo,
            deptRepo,
            chunkRepo,
            txTemplate
        );

        DocumentIngestionContext v2Context = new DocumentIngestionContext(
            docId,
            deptId,
            "departments/" + deptId + "/" + docId + "/v2/policy.pdf",
            "policy.pdf",
            "pdf",
            AccessLevel.DEPARTMENT,
            2
        );
        when(docRepo.touchProcessingHeartbeat(docId, 2)).thenReturn(1);
        assertThat(stateService.isActiveProcessingVersion(docId, 2)).isTrue();
        verify(docRepo).touchProcessingHeartbeat(docId, 2);

        when(docRepo.markCompleted(docId, 2, 8)).thenReturn(1);
        when(docRepo.findById(docId)).thenReturn(Optional.empty());

        assertThat(stateService.markCompleted(v2Context, 8)).isTrue();
        InOrder order = inOrder(docRepo, chunkRepo, deptRepo);
        order.verify(docRepo).markCompleted(docId, 2, 8);
        order.verify(chunkRepo).deleteByDocumentIdAndVersionFromIndex(docId, 2, 8);
        order.verify(chunkRepo).deleteByDocumentIdAndVersionLessThan(docId, 2);
        order.verify(deptRepo).incrementCacheVersion(deptId);

        assertThat(com.documind.infrastructure.config.IngestionAsyncConfig.class
            .isAnnotationPresent(org.springframework.scheduling.annotation.EnableScheduling.class))
            .as("IngestionAsyncConfig must enable @Scheduled stale ingestion recovery")
            .isTrue();
        assertThatCode(() -> {
            var method = DocumentIngestionWorker.class.getDeclaredMethod("recoverStaleDocumentsScheduled");
            assertThat(method.isAnnotationPresent(org.springframework.scheduling.annotation.Scheduled.class)).isTrue();
        }).doesNotThrowAnyException();
    }

    @Test
    void markCompletedSchedulesPostCommitCacheSyncForDepartmentAndPublicScopes() {
        UUID docId = UUID.randomUUID();
        UUID deptId = UUID.randomUUID();
        DocumentRepository docRepo = mock(DocumentRepository.class);
        DepartmentRepository deptRepo = mock(DepartmentRepository.class);
        DocumentChunkVectorRepository chunkRepo = mock(DocumentChunkVectorRepository.class);
        RagCacheService ragCacheService = mock(RagCacheService.class);
        TransactionTemplate txTemplate = new TransactionTemplate(new NoOpTransactionManager());

        DocumentIngestionStateService stateService = new DocumentIngestionStateService(
            docRepo,
            deptRepo,
            chunkRepo,
            txTemplate,
            ragCacheService
        );

        var dept = new com.documind.domain.entity.DepartmentEntity();
        dept.setId(deptId);
        DocumentEntity doc = new DocumentEntity();
        doc.setId(docId);
        doc.setDepartment(dept);
        doc.setAccessLevel(AccessLevel.DEPARTMENT);

        DocumentIngestionContext ctx = new DocumentIngestionContext(
            docId, deptId, "departments/" + deptId + "/" + docId + "/v1/doc.txt", "doc.txt", "txt", AccessLevel.DEPARTMENT, 1
        );

        when(docRepo.markCompleted(docId, 1, 5)).thenReturn(1);
        when(docRepo.findById(docId)).thenReturn(Optional.of(doc));
        assertThat(stateService.markCompleted(ctx, 5)).isTrue();
        verify(deptRepo).incrementCacheVersion(deptId);
        verify(ragCacheService).schedulePostCommitSyncForDepartments(List.of(deptId));

        doc.setAccessLevel(AccessLevel.PUBLIC);
        assertThat(stateService.markCompleted(ctx, 5)).isTrue();
        verify(deptRepo).incrementAllCacheVersions();
        verify(ragCacheService).schedulePostCommitSyncForAllDepartments();

        // Superseded version (0 rows updated) -> never triggers cache sync
        org.mockito.Mockito.clearInvocations(ragCacheService);
        when(docRepo.markCompleted(docId, 1, 5)).thenReturn(0);
        assertThat(stateService.markCompleted(ctx, 5)).isFalse();
        verifyNoInteractions(ragCacheService);
    }

    private static final class NoOpTransactionManager extends AbstractPlatformTransactionManager {

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
