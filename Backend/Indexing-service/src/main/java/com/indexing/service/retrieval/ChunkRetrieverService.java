package com.indexing.service.retrieval;

import com.indexing.service.embedding.EmbeddingProvider;
import com.indexing.service.embedding.VectorText;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.util.*;

// Finds the stored chunks that are closest in meaning to a question, inside one repository.
// Mode 1 (default): vector search only.
// Mode 2 (hybrid): vector search and PostgreSQL full-text search, merged with Reciprocal Rank Fusion.
@Service
public class ChunkRetrieverService {

    // Limits that protect the embedding model and the database from oversized requests.
    static final int MAX_QUESTION_CHARS = 1000;
    static final int MAX_LIMIT = 20;     // maximum chunks the caller can request

    // How many candidates each search contributes before the lists are merged.
    static final int CANDIDATES = 40;

    // Fetch extra candidates before filtering and diversifying results.
    static final int FETCH = 40;

    // Maximum number of chunks allowed from one file.
    static final int MAX_PER_FILE = 2;

    // The standard constant for Reciprocal Rank Fusion
    private static final int RRF_K = 60;

    // Question words that carry no meaning for code search.
    private static final Set<String> STOP_WORDS = Set.of(
            "which", "what", "where", "when", "how", "the", "and", "for",
            "are", "does", "that", "this", "with", "its", "into", "from");

    // Words that describe the user's request rather than the code itself.
    private static final Set<String> QUESTIONS_WORDS = Set.of(
            "explain", "describe", "summarize", "summary",
            "overview", "tell", "show", "list", "give", "walk");

    // Remove a keyword if it appears in more than 30% of repository chunks.
    static final double MAX_WORD_SHARE = 0.30;

    // query to search
    private static final String SEARCH_SQL = """
            SELECT c.id, c.file_path, c.start_line, c.end_line, c.content,
                   c.embedding <=> ?::vector AS distance
            FROM code_chunks c
            JOIN repositories r ON r.id = c.repository_id
            WHERE r.user_login = ?
              AND r.github_owner = ?
              AND r.repo_name = ?
            ORDER BY c.embedding <=> ?::vector
            LIMIT ?
            """;

    // Hybrid search.
    private static final String HYBRID_SQl = """
            WITH semantic AS (
                -- Search 1: meaning. Closest vectors first.
                SELECT c.id, ROW_NUMBER() OVER (ORDER BY c.embedding <=> ?::vector) AS rnk
                FROM code_chunks c
                JOIN repositories r ON r.id = c.repository_id
                WHERE r.user_login = ? AND r.github_owner = ? AND r.repo_name = ?
                ORDER BY c.embedding <=> ?::vector
                LIMIT ?
            ),
            keyword AS (
                -- Search 2: exact words in the file path or the code. Best word match first.
                SELECT c.id, ROW_NUMBER() OVER (ORDER BY ts_rank(
                           to_tsvector('english', c.file_Path || ' ' || c.content),
                           to_tsquery('english', ?)) DESC) AS rnk
                FROM code_chunks c
                JOIN repositories r ON r.id = c.repository_id
                WHERE r.user_login = ? AND r.github_owner = ? AND r.repo_name = ?
                  AND to_tsvector('english', c.file_Path || ' ' || c.content) @@ to_tsquery('english', ?)
                ORDER BY rnk
                LIMIT ?
            ),
            fused AS (
                -- Merge: a chunk found by both searches gets both scores added.
                SELECT COALESCE(s.id, k.id) AS id,
                       COALESCE(1.0 / (60 + s.rnk), 0) + COALESCE(1.0 / (60 + k.rnk), 0) AS score
                FROM semantic s
                FULL OUTER JOIN keyword k ON s.id = k.id
            )
            SELECT c.id, c.file_path, c.start_line, c.end_line, c.content, -f.score AS distance
            FROM fused f
            JOIN code_chunks c ON c.id = f.id
            ORDER BY f.score DESC
            LIMIT ?
            """;

    private static final RowMapper<RetrievedChunk> MAPPER = (rs, rowNum) -> new RetrievedChunk(
            rs.getLong("id"),
            rs.getString("file_path"),
            rs.getInt("start_line"),
            rs.getInt("end_line"),
            rs.getString("content"),
            rs.getDouble("distance"));

    private final EmbeddingProvider embeddingProvider;
    private final JdbcTemplate jdbcTemplate;

    // Off by default. Set DEVPILOT_RETRIEVAL_HYBRID=true to turn hybrid search on.
    @Value("${devpilot.retrieval.hybrid:false}")
    private boolean hybrid;

    // Constructor injection
    public ChunkRetrieverService(EmbeddingProvider embeddingProvider, JdbcTemplate jdbcTemplate) {
        this.embeddingProvider = embeddingProvider;
        this.jdbcTemplate = jdbcTemplate;
    }

// ------ Returns up to "limit" chunks from one repository, closest to the question first ------
    public List<RetrievedChunk> search(String userLogin, String githubOwner, String repoName, String question, int limit) {
        // Check the input before calling the embedding model, which costs time.
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question must not be empty");
        }

        if (question.length() > MAX_QUESTION_CHARS) {
            throw new IllegalArgumentException("question must be " + MAX_QUESTION_CHARS + " characters or fewer");
        }

        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }

        // Turn the question into a vector, using the same model that indexed the code.
        float[] queryVector = embeddingProvider.embed(List.of(question.trim())).get(0);
        String vectorText = VectorText.toLiteral(queryVector);

        String keywords = toKeywordQuery(question.trim(), githubOwner, repoName);
        keywords = dropCommonWords(keywords, userLogin, githubOwner, repoName);

        List<RetrievedChunk> ranked;

        // If the question has no useful words use vector search alone.
        if (hybrid && !keywords.isEmpty()) {
            ranked = jdbcTemplate.query(HYBRID_SQl, MAPPER, vectorText, userLogin, githubOwner, repoName,
                    vectorText, CANDIDATES, keywords, userLogin, githubOwner, repoName, keywords, CANDIDATES,
                    FETCH
            );
        }
        else {
            // Vector-only search.
            ranked = jdbcTemplate.query(
                    SEARCH_SQL,
                    MAPPER,
                    vectorText,
                    userLogin,
                    githubOwner,
                    repoName,
                    vectorText,
                    FETCH
            );
        }

        // Remove test fixtures and diversify results across files.
        return diversify(ranked, limit);
    }

//------ Filters test fixtures and limits chunks from each file ------
    static List<RetrievedChunk> diversify(List<RetrievedChunk> ranked, int limit) {

        Map<String, Integer> perFile = new HashMap<>();
        List<RetrievedChunk> kept = new ArrayList<>();

        for (RetrievedChunk chunk : ranked) {

            // Normalize Windows/Linux path separators.
            String path = chunk.filePath().replace('\\', '/').toLowerCase(Locale.ROOT);

            // Test fixtures are not implementation evidence.
            // Ignore test code and test fixtures.
            if (path.contains("src/test/")
                    || path.contains("/__tests__/")
                    || path.endsWith(".spec.ts")
                    || path.endsWith(".spec.js")
                    || path.endsWith(".test.ts")
                    || path.endsWith(".test.js")) {
                continue;
            }

            int count = perFile.getOrDefault(path, 0);

            // Allow at most two chunks from one file.
            if (count >= MAX_PER_FILE) {
                continue;
            }

            perFile.put(path, count + 1);
            kept.add(chunk);

            if (kept.size() == limit) {
                break;
            }
        }

        return kept;
    }

// ------ Turns a question into search words joined with " | " (OR). Only letters and digits are kept ------
    // so the text is always safe for to_tsquery.
    static String toKeywordQuery(String question, String owner, String name) {
        Set<String> excluded = new HashSet<>();
        for (String part : (owner + " " + name).toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            excluded.add(part);
        }

        List<String> words = new ArrayList<>();
        for (String word : question.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (word.length() >= 3
                    && !STOP_WORDS.contains(word)
                    && !QUESTIONS_WORDS.contains(word)
                    && !excluded.contains(word)) {
                words.add(word);
            }
        }
        return String.join(" | ", words);
    }

// ------ Removes keywords that appear in too many chunks of this repository ------
    private String dropCommonWords(String keywords, String userLogin, String githubOwner, String repoName) {
        if (keywords.isEmpty()) {
            return keywords;
        }

        String sql = """
            WITH repo_chunks AS (
                SELECT c.file_path, c.content
                FROM code_chunks c
                JOIN repositories r ON r.id = c.repository_id
                WHERE r.user_login = ?
                  AND r.github_owner = ?
                  AND r.repo_name = ?
            ),
            total AS (
                SELECT COUNT(*) AS chunk_count
                FROM repo_chunks
            ),
            word_hits AS (
                SELECT
                    w.word,
                    w.ord,
                    COUNT(*) FILTER (
                        WHERE to_tsvector(
                            'english',
                            c.file_path || ' ' || c.content
                        ) @@ to_tsquery('english', w.word)
                    ) AS hits
                FROM unnest(string_to_array(?, ' | '))
                     WITH ORDINALITY AS w(word, ord)
                CROSS JOIN repo_chunks c
                GROUP BY w.word, w.ord
            )
            SELECT string_agg(w.word, ' | ' ORDER BY w.ord)
            FROM word_hits w
            CROSS JOIN total t
            WHERE t.chunk_count > 0
              AND w.hits::double precision / t.chunk_count <= ?
            """;

        String filtered = jdbcTemplate.queryForObject(
                sql,
                String.class,
                userLogin,
                githubOwner,
                repoName,
                keywords,
                MAX_WORD_SHARE
        );

        return filtered == null ? "" : filtered;
    }
}
