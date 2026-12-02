package com.documind.infrastructure.vector;

import com.documind.domain.enums.AccessLevel;
import com.documind.service.rag.RbacVectorScope;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * {@link JdbcClient} PostgreSQL Full-Text Search repository over {@code document_chunks.fts_vector}
 * pushing RBAC predicates down before {@code LIMIT} to prevent cross-department Top-K crowding.
 */
@Repository
public class DocumentChunkFtsRepository {

    private final ObjectProvider<JdbcClient> jdbcClientProvider;

    @Autowired
    public DocumentChunkFtsRepository(ObjectProvider<JdbcClient> jdbcClientProvider) {
        this.jdbcClientProvider = Objects.requireNonNull(jdbcClientProvider, "jdbcClientProvider must not be null");
    }

    public List<FtsChunkHit> search(
        RbacVectorScope rbacScope,
        List<String> structuredCodes,
        List<String> scopedCodes,
        List<String> contentTerms,
        List<UUID> vectorCandidateIds,
        int limit
    ) {
        Objects.requireNonNull(rbacScope, "rbacScope must not be null");
        List<String> sCodes = sanitizeInputs(structuredCodes);
        List<String> cCodes = sanitizeInputs(scopedCodes);
        List<String> terms = sanitizeInputs(contentTerms);
        List<UUID> vectorIds = sanitizeUuids(vectorCandidateIds);
        if (limit < 1 || (sCodes.isEmpty() && (vectorIds.isEmpty() || (cCodes.isEmpty() && terms.isEmpty())))) {
            return List.of();
        }

        Map<String, Object> params = new LinkedHashMap<>();
        String rbacWhere = buildRbacWhereClause(rbacScope, params);
        String structuredTsQuery = buildJoinedTsQuery("phraseto_tsquery", "scode", sCodes, params);
        String scopedTsQuery = vectorIds.isEmpty() ? null : buildJoinedTsQuery("phraseto_tsquery", "ccode", cCodes, params);
        String termTsQuery = vectorIds.isEmpty() ? null : buildJoinedTsQuery("plainto_tsquery", "term", terms, params);
        String scopedOrTermTsQuery = combineTsQueries(scopedTsQuery, termTsQuery);
        String rankTsQuery = combineTsQueries(structuredTsQuery, scopedOrTermTsQuery);

        String ftsPredicate;
        if (structuredTsQuery != null && scopedOrTermTsQuery != null) {
            params.put("vectorIds", vectorIds);
            ftsPredicate = "(fts_vector @@ (" + structuredTsQuery + ") OR (id IN (:vectorIds) AND fts_vector @@ (" + scopedOrTermTsQuery + ")))";
        } else if (structuredTsQuery != null) {
            ftsPredicate = "fts_vector @@ (" + structuredTsQuery + ")";
        } else {
            params.put("vectorIds", vectorIds);
            ftsPredicate = "id IN (:vectorIds) AND fts_vector @@ (" + scopedOrTermTsQuery + ")";
        }

        String structuredMatchExpr = structuredTsQuery != null ? "(fts_vector @@ (" + structuredTsQuery + "))" : "FALSE";
        String scopedMatchExpr = scopedTsQuery != null ? "(fts_vector @@ (" + scopedTsQuery + "))" : "FALSE";
        String matchedTermCountExpr = vectorIds.isEmpty() ? "0" : buildMatchedTermCountExpr(terms);
        params.put("limit", limit);

        String sql = """
            SELECT id::text AS chunk_id,
                   document_id,
                   metadata->>'department_id' AS department_id,
                   metadata->>'access_level' AS access_level,
                   doc_version,
                   chunk_index,
                   page_number,
                   metadata->>'section_heading' AS section_heading,
                   content,
                   COALESCE(ts_rank_cd(fts_vector, (%s), 32), 0.0)::double precision AS fts_rank_score,
                   %s AS structured_code_match,
                   %s AS scoped_code_match,
                   %s AS matched_term_count
            FROM document_chunks
            WHERE (%s)
              AND (%s)
            ORDER BY structured_code_match DESC, scoped_code_match DESC, fts_rank_score DESC, id ASC
            LIMIT :limit
            """.formatted(rankTsQuery, structuredMatchExpr, scopedMatchExpr, matchedTermCountExpr, rbacWhere, ftsPredicate);

        JdbcClient.StatementSpec spec = jdbcClientProvider.getObject().sql(sql);
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            spec = spec.param(entry.getKey(), entry.getValue());
        }
        return spec.query((rs, rowNum) -> mapRow(rs)).list();
    }

    private static String buildRbacWhereClause(RbacVectorScope rbacScope, Map<String, Object> params) {
        return switch (rbacScope.caller().role()) {
            case SYSTEM_ADMIN -> {
                if (rbacScope.filterDepartmentId() != null) {
                    params.put("rbacDeptId", rbacScope.filterDepartmentId().toString());
                    yield "metadata->>'department_id' = :rbacDeptId "
                        + "AND metadata->>'access_level' IN ('PUBLIC', 'DEPARTMENT', 'CONFIDENTIAL')";
                }
                yield "metadata->>'access_level' IN ('PUBLIC', 'DEPARTMENT', 'CONFIDENTIAL')";
            }
            case DEPARTMENT_MANAGER -> {
                params.put("rbacDeptId", rbacScope.caller().departmentId().toString());
                yield "(metadata->>'access_level' = 'PUBLIC' OR metadata->>'department_id' = :rbacDeptId)";
            }
            case STANDARD_EMPLOYEE -> {
                params.put("rbacDeptId", rbacScope.caller().departmentId().toString());
                yield "(metadata->>'access_level' = 'PUBLIC' "
                    + "OR (metadata->>'department_id' = :rbacDeptId AND metadata->>'access_level' = 'DEPARTMENT'))";
            }
        };
    }

    private static String buildJoinedTsQuery(
        String pgFunction,
        String paramPrefix,
        List<String> values,
        Map<String, Object> params
    ) {
        if (values.isEmpty()) {
            return null;
        }
        List<String> clauses = new ArrayList<>(values.size());
        for (int i = 0; i < values.size(); i++) {
            String paramName = paramPrefix + i;
            params.put(paramName, values.get(i));
            clauses.add(pgFunction + "('simple', :" + paramName + ")");
        }
        return String.join(" || ", clauses);
    }

    private static String combineTsQueries(String exactTsQuery, String termTsQuery) {
        if (exactTsQuery != null && termTsQuery != null) {
            return "(" + exactTsQuery + ") || (" + termTsQuery + ")";
        }
        return exactTsQuery != null ? exactTsQuery : termTsQuery;
    }

    private static String buildMatchedTermCountExpr(List<String> terms) {
        if (terms.isEmpty()) {
            return "0";
        }
        List<String> parts = new ArrayList<>(terms.size());
        for (int i = 0; i < terms.size(); i++) {
            parts.add("CASE WHEN fts_vector @@ plainto_tsquery('simple', :term" + i + ") THEN 1 ELSE 0 END");
        }
        return "(" + String.join(" + ", parts) + ")";
    }

    private static List<String> sanitizeInputs(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<String> cleaned = new ArrayList<>(raw.size());
        for (String item : raw) {
            if (item != null && !item.isBlank()) {
                cleaned.add(item.trim());
            }
        }
        return List.copyOf(cleaned);
    }

    private static List<UUID> sanitizeUuids(List<UUID> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        Set<UUID> cleaned = new LinkedHashSet<>();
        for (UUID id : raw) {
            if (id != null) {
                cleaned.add(id);
            }
        }
        return List.copyOf(cleaned);
    }

    private static FtsChunkHit mapRow(ResultSet rs) throws SQLException {
        String chunkId = rs.getString("chunk_id");
        UUID documentId = rs.getObject("document_id", UUID.class);
        UUID departmentId = parseUuid(rs.getString("department_id"));
        AccessLevel accessLevel = parseAccessLevel(rs.getString("access_level"));
        int docVersion = rs.getInt("doc_version");
        int chunkIndex = rs.getInt("chunk_index");
        Integer pageNumber = rs.getObject("page_number", Integer.class);
        String sectionHeading = rs.getString("section_heading");
        if (sectionHeading != null && sectionHeading.isBlank()) {
            sectionHeading = null;
        }
        String content = rs.getString("content");
        double ftsRankScore = rs.getDouble("fts_rank_score");
        boolean structuredCodeMatch = rs.getBoolean("structured_code_match");
        boolean scopedCodeMatch = rs.getBoolean("scoped_code_match");
        int matchedTermCount = rs.getInt("matched_term_count");
        return new FtsChunkHit(
            chunkId,
            documentId,
            departmentId,
            accessLevel,
            docVersion,
            chunkIndex,
            pageNumber,
            sectionHeading,
            content != null ? content : "",
            Double.isFinite(ftsRankScore) ? ftsRankScore : 0.0d,
            structuredCodeMatch,
            scopedCodeMatch,
            matchedTermCount
        );
    }

    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private static AccessLevel parseAccessLevel(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return AccessLevel.valueOf(value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    public record FtsChunkHit(
        String chunkId,
        UUID documentId,
        UUID departmentId,
        AccessLevel accessLevel,
        int docVersion,
        int chunkIndex,
        Integer pageNumber,
        String sectionHeading,
        String content,
        double ftsRankScore,
        boolean structuredCodeMatch,
        boolean scopedCodeMatch,
        int matchedTermCount
    ) {
    }
}
