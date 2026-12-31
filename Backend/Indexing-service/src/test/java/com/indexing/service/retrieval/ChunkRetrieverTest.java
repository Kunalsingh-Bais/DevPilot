package com.indexing.service.retrieval;

import com.indexing.service.embedding.EmbeddingProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class ChunkRetrieverTest {

    // Empty questions must not cost an embedding call.
    @Mock
    private EmbeddingProvider embeddingProvider;

    @Mock
    private JdbcTemplate jdbcTemplate;

    @InjectMocks
    private ChunkRetrieverService chunkRetrieverService;

    @Test
    void rejectsBlankQuestionsBeforeEmbedding() {
        assertThatThrownBy(() -> chunkRetrieverService.search("alice","spring-projects", "spring-petclinic", "  ", 5))
                .isInstanceOf(IllegalArgumentException.class);
        // Empty questions must not cost an embedding call.
        verifyNoInteractions(embeddingProvider);
    }

    @Test
    void rejectsLimitAboveMaximum() {
        assertThatThrownBy(() -> chunkRetrieverService.search("alice","spring-projects", "spring-petclinic", "login", 21))
                .isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void keywordQueryDropsTheReposiotryName() {
        assertThat(ChunkRetrieverService.toKeywordQuery("How does devPilot authenticate users?",
                "Kunalsingh-Bais", "DevPilot"))
                .isEqualTo("authenticate | users");
    }

    @Test
    void diversifyKeepsTwoChunksPerFileAndSkipsTestFixtures() {

        List<RetrievedChunk> ranked = List.of(
                new RetrievedChunk(1L, "src/main/java/Big.java", 1, 80, "code", 0.1),
                new RetrievedChunk(2L, "src/main/java/Big.java", 81, 160, "code", 0.2),
                new RetrievedChunk(3L, "src/main/java/Big.java", 161, 240, "code", 0.3),
                new RetrievedChunk(4L, "src/test/resources/questions.txt", 1, 10, "test", 0.4),
                new RetrievedChunk(5L, "src/main/java/Other.java", 1, 40, "code", 0.5)
        );

        List<RetrievedChunk> result =
                ChunkRetrieverService.diversify(ranked, 5);

        assertThat(result)
                .extracting(RetrievedChunk::id)
                .containsExactly(1L, 2L, 5L);
    }

    @Test
    void removesQuestionWordsFromKeywordQuery() {
        assertThat(ChunkRetrieverService.toKeywordQuery(
                "Explain the chat-service workflow", "x", "y"))
                .isEqualTo("chat | service | workflow");
    }

    @Test
    void removesRepositoryOwnerAndNameFromKeywords() {
        assertThat(ChunkRetrieverService.toKeywordQuery(
                "Explain the DevPilot repository workflow",
                "Kunalsingh-Bais",
                "DevPilot"))
                .isEqualTo("repository | workflow");
    }

    @Test
    void returnsEmptyWhenQuestionContainsOnlyExcludedWords() {
        assertThat(ChunkRetrieverService.toKeywordQuery(
                "Explain the overview", "x", "y"))
                .isEmpty();
    }
}
