package com.taskpilot.ai.rag.service;

import com.taskpilot.ai.rag.config.RagEmbeddingProperties;
import com.taskpilot.ai.rag.domain.DocumentStatus;
import com.taskpilot.ai.rag.domain.StagedChunk;
import com.taskpilot.ai.rag.entity.DocumentEntity;
import com.taskpilot.ai.rag.repository.DocumentChunkRepository;
import com.taskpilot.ai.rag.repository.DocumentChunkStagingRepository;
import com.taskpilot.ai.rag.repository.DocumentRepository;
import com.taskpilot.infrastructure.storage.StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@org.mockito.junit.jupiter.MockitoSettings(strictness = org.mockito.quality.Strictness.LENIENT)
class DocumentIngestionServiceImplTest {

    @Mock
    private DocumentRepository documentRepository;
    @Mock
    private DocumentChunkRepository documentChunkRepository;
    @Mock
    private DocumentChunkStagingRepository stagingRepository;
    @Mock
    private StorageService storageService;
    @Mock
    private DocumentTextExtractor documentTextExtractor;
    @Mock
    private DocumentChunker documentChunker;
    @Mock
    private EmbeddingGateway embeddingGateway;
    @Mock
    private JdbcTemplate jdbcTemplate;

    private RagEmbeddingProperties properties;
    private DocumentIngestionServiceImpl ingestionService;

    @BeforeEach
    void setUp() {
        properties = new RagEmbeddingProperties();
        ingestionService = new DocumentIngestionServiceImpl(
                documentRepository,
                documentChunkRepository,
                stagingRepository,
                storageService,
                documentTextExtractor,
                documentChunker,
                embeddingGateway,
                properties,
                jdbcTemplate,
                null
        );
    }

    @Test
    @DisplayName("Step 5 Test J — Atomic publication: SELECT FOR UPDATE, completeness verification, delete published, insert staging chunks, READY, and post-commit staging cleanup")
    void testIngestDocumentSuccess() throws IOException {
        DocumentEntity doc = DocumentEntity.builder()
                .id(1L)
                .projectId(10L)
                .storageKey("documents/spec.pdf")
                .originalFilename("spec.pdf")
                .contentType("application/pdf")
                .status(DocumentStatus.PROCESSING)
                .processingVersion(1)
                .build();

        when(documentRepository.findById(1L)).thenReturn(Optional.of(doc));
        when(stagingRepository.hasStagedChunks(1L)).thenReturn(false);
        when(storageService.downloadFile("documents", "documents/spec.pdf"))
                .thenReturn(new ByteArrayInputStream("mock stream".getBytes()));
        when(documentTextExtractor.extractText(any(), eq("spec.pdf"), eq("application/pdf")))
                .thenReturn("Parsed specification document text");
        when(documentChunker.chunkText("Parsed specification document text"))
                .thenReturn(List.of("chunk 1", "chunk 2"));

        StagedChunk staged1 = new StagedChunk(101L, 1L, 0, "chunk 1", null, Instant.now());
        StagedChunk staged2 = new StagedChunk(102L, 1L, 1, "chunk 2", null, Instant.now());
        when(stagingRepository.findPendingChunks(eq(1L), anyInt()))
                .thenReturn(List.of(staged1, staged2), java.util.Collections.emptyList());

        float[] vec1 = new float[768];
        float[] vec2 = new float[768];
        vec1[0] = 0.5f;
        vec2[0] = 0.8f;
        when(embeddingGateway.embedForIngestion(List.of("title: spec | text: chunk 1", "title: spec | text: chunk 2")))
                .thenReturn(List.of(vec1, vec2));

        when(stagingRepository.updateEmbeddingsFenced(eq(1L), eq(1), anyList(), anyList())).thenReturn(2);

        // Mock JDBC lease renewal and publication
        when(jdbcTemplate.update(contains("lease_until = NOW() + INTERVAL '3 minutes'"), eq(1L), eq(1))).thenReturn(1);
        when(jdbcTemplate.query(contains("FOR UPDATE"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn(List.of(1L));
        when(jdbcTemplate.queryForObject(contains("COUNT(*) FROM document_chunk_staging"), eq(Long.class), eq(1L)))
                .thenReturn(0L);
        when(stagingRepository.copyStagedToPublished(1L, 10L)).thenReturn(2);
        when(jdbcTemplate.update(contains("status = 'READY'"), eq(1L), eq(1))).thenReturn(1);

        ingestionService.ingestDocument(1L, 1);

        verify(stagingRepository).stageInitialChunks(1L, List.of("chunk 1", "chunk 2"));
        verify(stagingRepository).updateEmbeddingsFenced(eq(1L), eq(1), eq(List.of(staged1, staged2)), eq(List.of(vec1, vec2)));
        verify(documentChunkRepository).deleteByDocumentId(1L);
        verify(stagingRepository).copyStagedToPublished(1L, 10L);
        verify(stagingRepository, atLeastOnce()).deleteStagedChunks(1L);
    }

    @Test
    @DisplayName("Step 5 Test I — Staging lifecycle: resume ingestion skips Tika parsing/chunking and only embeds pending chunks from staging")
    void testResumeIngestionFromPendingChunksWithoutReparsing() {
        DocumentEntity doc = DocumentEntity.builder()
                .id(5L)
                .projectId(10L)
                .storageKey("documents/large.pdf")
                .originalFilename("large.pdf")
                .status(DocumentStatus.PROCESSING)
                .processingVersion(2)
                .build();

        when(documentRepository.findById(5L)).thenReturn(Optional.of(doc));
        // Staged chunks already exist from previous attempt
        when(stagingRepository.hasStagedChunks(5L)).thenReturn(true);

        // Only chunk 2 is pending (chunk 1 was already embedded in previous attempt)
        StagedChunk pendingChunk2 = new StagedChunk(202L, 5L, 1, "chunk 2 remaining", null, Instant.now());
        when(stagingRepository.findPendingChunks(eq(5L), anyInt()))
                .thenReturn(List.of(pendingChunk2), java.util.Collections.emptyList());

        float[] vec2 = new float[768];
        vec2[0] = 0.42f;
        when(embeddingGateway.embedForIngestion(List.of("title: large | text: chunk 2 remaining"))).thenReturn(List.of(vec2));
        when(stagingRepository.updateEmbeddingsFenced(eq(5L), eq(2), anyList(), anyList())).thenReturn(1);

        when(jdbcTemplate.update(contains("lease_until = NOW() + INTERVAL '3 minutes'"), eq(5L), eq(2))).thenReturn(1);
        when(jdbcTemplate.query(contains("FOR UPDATE"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn(List.of(5L));
        when(jdbcTemplate.queryForObject(contains("COUNT(*) FROM document_chunk_staging"), eq(Long.class), eq(5L)))
                .thenReturn(0L);
        when(stagingRepository.copyStagedToPublished(5L, 10L)).thenReturn(2);
        when(jdbcTemplate.update(contains("status = 'READY'"), eq(5L), eq(2))).thenReturn(1);

        // WHEN
        ingestionService.ingestDocument(5L, 2);

        // THEN
        // Neither storage download nor text extraction nor chunking was called!
        verifyNoInteractions(storageService);
        verifyNoInteractions(documentTextExtractor);
        verifyNoInteractions(documentChunker);

        // Only chunk 2 was embedded and updated with fencing
        verify(embeddingGateway).embedForIngestion(List.of("title: large | text: chunk 2 remaining"));
        verify(stagingRepository).updateEmbeddingsFenced(eq(5L), eq(2), eq(List.of(pendingChunk2)), eq(List.of(vec2)));

        // Atomic publication succeeded
        verify(documentChunkRepository).deleteByDocumentId(5L);
        verify(stagingRepository).copyStagedToPublished(5L, 10L);
        verify(stagingRepository).deleteStagedChunks(5L);
    }

    @Test
    @DisplayName("Verify quota backpressure transitions to RETRY_WAIT without incrementing retry_count")
    void testLocalQuotaBackpressureHandling() {
        DocumentEntity doc = DocumentEntity.builder()
                .id(6L)
                .projectId(10L)
                .status(DocumentStatus.PROCESSING)
                .processingVersion(3)
                .retryCount(0)
                .build();

        when(documentRepository.findById(6L)).thenReturn(Optional.of(doc));
        when(stagingRepository.hasStagedChunks(6L)).thenReturn(true);

        StagedChunk pendingChunk = new StagedChunk(301L, 6L, 40, "chunk 41", null, Instant.now());
        when(stagingRepository.findPendingChunks(eq(6L), anyInt()))
                .thenReturn(List.of(pendingChunk));

        when(jdbcTemplate.update(contains("lease_until = NOW() + INTERVAL '3 minutes'"), eq(6L), eq(3))).thenReturn(1);

        // EmbeddingGateway throws QuotaBackpressureException
        when(embeddingGateway.embedForIngestion(List.of("title: none | text: chunk 41")))
                .thenThrow(new QuotaBackpressureException(45000L));

        // WHEN
        ingestionService.ingestDocument(6L, 3);

        // THEN: Transition to RETRY_WAIT with next_attempt_at = NOW() + 45000ms, retry_count NOT touched
        verify(jdbcTemplate).update(
                contains("RETRY_WAIT"),
                eq(45000L),
                contains("yielding for 45s"),
                eq(6L),
                eq(3)
        );
        // Verify retry_count increment SQL was NOT invoked
        verify(jdbcTemplate, never()).update(
                contains("retry_count = ?"),
                any(), any(), any(), any(), any()
        );
    }

    @Test
    @DisplayName("Verify ingestion retryable failure increments retry_count and sets RETRY_WAIT")
    void testIngestDocumentRetryableFailureHandling() throws IOException {
        DocumentEntity doc = DocumentEntity.builder()
                .id(2L)
                .projectId(10L)
                .storageKey("documents/corrupt.docx")
                .originalFilename("corrupt.docx")
                .contentType("application/vnd.openxmlformats-officedocument.wordprocessingml.document")
                .status(DocumentStatus.PROCESSING)
                .processingVersion(2)
                .retryCount(1)
                .build();

        when(documentRepository.findById(2L)).thenReturn(Optional.of(doc));
        when(stagingRepository.hasStagedChunks(2L)).thenReturn(false);
        when(storageService.downloadFile("documents", "documents/corrupt.docx"))
                .thenThrow(new IOException("S3 connection timeout"));

        when(jdbcTemplate.query(contains("SELECT retry_count"), any(PreparedStatementSetter.class), any(RowMapper.class)))
                .thenReturn(List.of(1));

        ingestionService.ingestDocument(2L, 2);

        // Verify conditional SQL update was executed for retry wait with retry_count = 2 (1 + 1)
        verify(jdbcTemplate).update(
                contains("RETRY_WAIT"),
                eq(2),
                anyLong(),
                contains("S3 connection timeout"),
                eq(2L),
                eq(2)
        );
    }

    @Test
    @DisplayName("Verify deleteDocument removes vector chunks, staging chunks, S3 file and document entity")
    void testDeleteDocumentSuccess() {
        DocumentEntity doc = DocumentEntity.builder()
                .id(3L)
                .projectId(100L)
                .storageKey("documents/delete-me.txt")
                .build();

        when(documentRepository.findById(3L)).thenReturn(Optional.of(doc));

        ingestionService.deleteDocument(3L);

        verify(documentChunkRepository).deleteByDocumentId(3L);
        verify(stagingRepository).deleteAllByDocumentId(3L);
        verify(storageService).deleteFile("documents", "documents/delete-me.txt");
        verify(documentRepository).delete(doc);
    }

    @Test
    @DisplayName("Verify ingestDocument throws IllegalArgumentException when document not found")
    void testIngestDocumentNotFound() {
        when(documentRepository.findById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> ingestionService.ingestDocument(999L, 1))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Document not found: 999");
    }

    @Test
    @DisplayName("Verify isRetryable correctly classifies 429, timeouts, and quota exceptions")
    void testErrorClassification() {
        assertThat(DocumentIngestionServiceImpl.isRetryable(new QuotaExceededException("Quota exhausted"))).isTrue();
        assertThat(DocumentIngestionServiceImpl.isRetryable(new IOException("Read timed out"))).isTrue();
        assertThat(DocumentIngestionServiceImpl.isRetryable(new RuntimeException("HTTP 429 Too Many Requests"))).isTrue();
        assertThat(DocumentIngestionServiceImpl.isRetryable(new RuntimeException("RESOURCE_EXHAUSTED"))).isTrue();

        // Permanent non-retryable
        assertThat(DocumentIngestionServiceImpl.isRetryable(new IllegalStateException("Empty text"))).isFalse();
        assertThat(DocumentIngestionServiceImpl.isRetryable(new IllegalArgumentException("Invalid format"))).isFalse();

        // Daily quota permanent failure
        assertThat(DocumentIngestionServiceImpl.isDailyQuotaExhausted(new RuntimeException("requests_per_day quota exceeded"))).isTrue();
        assertThat(DocumentIngestionServiceImpl.isRetryable(new RuntimeException("requests_per_day quota exceeded"))).isFalse();
    }

    @Test
    @DisplayName("Verify parseRetryAfterSeconds parses provider retry messages")
    void testParseRetryAfterSeconds() {
        long delay = DocumentIngestionServiceImpl.parseRetryAfterSeconds(
                new RuntimeException("Quota exceeded for model: please retry in 18.2s")
        );
        assertThat(delay).isEqualTo(19L);

        long zeroDelay = DocumentIngestionServiceImpl.parseRetryAfterSeconds(
                new RuntimeException("Generic quota error")
        );
        assertThat(zeroDelay).isEqualTo(0L);
    }
}
