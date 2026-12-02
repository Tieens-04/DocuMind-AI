-- ============================================================================
-- DocuMind AI — V9 PostgreSQL FTS Hybrid Search Column & GIN Index
-- Maintenance-window migration (ACCESS EXCLUSIVE table rewrite + non-concurrent GIN build).
-- Keeps PgVectorStore 4-column contract intact while auto-syncing metadata
-- updates (including document renames) after V7 BEFORE triggers.
-- ============================================================================

ALTER TABLE document_chunks
    ADD COLUMN fts_vector tsvector
        GENERATED ALWAYS AS (
            to_tsvector(
                'simple',
                coalesce(content, '') || ' ' ||
                coalesce(metadata->>'file_name', '') || ' ' ||
                regexp_replace(coalesce(metadata->>'file_name', ''), '\.', ' ', 'g') || ' ' ||
                coalesce(metadata->>'section_heading', '')
            )
        ) STORED;

CREATE INDEX idx_document_chunks_fts_gin
    ON document_chunks USING gin (fts_vector);
