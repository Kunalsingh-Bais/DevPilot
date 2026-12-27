package com.chat.service.service;

import com.chat.service.answer.CitationValidator;
import com.chat.service.client.IndexingServiceClient;
import com.chat.service.client.IndexingServiceClient.RepositoryStatus;
import com.chat.service.client.IndexingServiceClient.SearchHit;
import com.chat.service.dto.AskResponse;
import com.chat.service.dto.AskResponse.Citation;
import com.chat.service.llm.LlmClient;
import com.chat.service.prompt.LabeledChunk;
import com.chat.service.prompt.PromptBuilder;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.*;

// The question-answering flow. It holds the rules; the controller only passes requests in.
@Service
public class AnswerService {

    // How many chunks we give the model
    static final int TOP_K = 8;

    static final int MAX_QUESTION_CHARS = 1000;

    private final IndexingServiceClient indexingServiceClient;
    private final LlmClient llmClient;

    // Constructor injection
    public AnswerService(IndexingServiceClient indexingServiceClient, LlmClient llmClient) {
        this.indexingServiceClient = indexingServiceClient;
        this.llmClient = llmClient;
    }

    // The normal (non-streaming) answer. It waits for the whole answer, then returns it.
    public AskResponse ask(String userLogin, String owner, String name, String question) {
        Prepared prepared = prepare(userLogin, owner, name, question);

        // No excerpts means no model call. The answer is the not-found text.
        String rawAnswer = prepared.labeled().isEmpty()
                ? null
                : llmClient.generate(prepared.prompt().system(), prepared.prompt().user());

        return finish(prepared, rawAnswer);
    }

    // The streaming answer. It sends events while the model writes, then sends the final checked answer.
    // Events: "status", "token" (each piece of text), "done" (final answer), "error".
    public void askStreaming(String userLogin, String owner, String name, String question, SseEmitter emitter) {
        try {
            Prepared prepared = prepare(userLogin, owner, name, question);
            send(emitter, "status", Map.of(
                    "message", "Found " + prepared.labeled().size() + " code excerpts. Writing answer..."));

            // Each piece of text goes to the browser as the model writes it.
            String rawAnswer = prepared.labeled().isEmpty()
                    ? null
                    : llmClient.stream(prepared.prompt().system(), prepared.prompt().user(),
                    piece -> send(emitter, "token", Map.of("text", piece)));

            // The same checks as the normal answer. The browser replaces the streamed text with this.
            send(emitter, "done", finish(prepared, rawAnswer));
            emitter.complete();

        } catch (RuntimeException ex) {
            send(emitter, "error", Map.of(
                    "message", ex.getMessage() == null ? "Unexpected error." : ex.getMessage()));
            emitter.complete();
        }
    }

    // Step A: check the input, confirm the repository is ready, search, and build the prompt.
    // It never calls the model, so it is safe to run before the answer starts.
    private Prepared prepare(String userLogin, String owner, String name, String question) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question must not be empty");
        }
        if (question.length() > MAX_QUESTION_CHARS) {
            throw new IllegalArgumentException("question must be " + MAX_QUESTION_CHARS + " characters or fewer");
        }
        String trimmed = question.trim();

        // Answer only from a finished index. The status also tells us the commit.
        RepositoryStatus status = indexingServiceClient.getStatus(userLogin, owner, name);
        if (!"COMPLETED".equals(status.status())) {
            throw new IllegalStateException(
                    "Repository is not ready for questions. Current status: " + status.status());
        }

        // Find the closest code chunks for this user's copy of the repository.
        List<SearchHit> hits = indexingServiceClient.search(userLogin, owner, name, trimmed, TOP_K);

        // Label the chunks C1, C2, ... in the order they were found.
        List<LabeledChunk> labeled = new ArrayList<>();
        for (int i = 0; i < hits.size(); i++) {
            labeled.add(new LabeledChunk("C" + (i + 1), hits.get(i)));
        }

        // Build the prompt only when there is something to show the model.
        PromptBuilder.Prompt prompt = labeled.isEmpty() ? null : PromptBuilder.build(trimmed, labeled);

        return new Prepared(owner, name, status, labeled, prompt);
    }

    // Step B: check the model's text and build the final answer the user sees.
    // rawAnswer is null when there were no excerpts, which means "not found".
    private AskResponse finish(Prepared prepared, String rawAnswer) {
        String commitSha = prepared.status().commitSha();

        // Nothing was retrieved, so there is nothing to cite. A not-found answer is never grounded.
        if (rawAnswer == null) {
            return new AskResponse(PromptBuilder.NOT_FOUND_TEXT, commitSha, List.of(), List.of(), false);
        }

        // Remove any citation label we never gave the model.
        List<String> allowedLabels = prepared.labeled().stream().map(LabeledChunk::label).toList();
        CitationValidator.Result validated = CitationValidator.validate(rawAnswer, allowedLabels);

        // A "not found" answer must not carry citations, even if the model added some.
        boolean notFound = validated.text().contains(PromptBuilder.NOT_FOUND_TEXT);
        String answerText = notFound ? PromptBuilder.NOT_FOUND_TEXT : validated.text();
        List<String> citedLabels = notFound ? List.of() : validated.usedLabels();

        // Turn each cited label into a GitHub link at the exact commit we indexed.
        List<AskResponse.Citation> citations = new ArrayList<>();
        for (String label : citedLabels) {
            SearchHit hit = findByLabel(prepared.labeled(), label);
            citations.add(new AskResponse.Citation(
                    label,
                    hit.filePath(),
                    hit.startLine(),
                    hit.endLine(),
                    githubUrl(prepared.owner(), prepared.name(), commitSha, hit)));
        }

        // List every chunk the search found. Mark "cited" only for the ones the answer used.
        Set<String> citedSet = new HashSet<>(citedLabels);
        List<AskResponse.Source> sources = prepared.labeled().stream()
                .map(l -> new AskResponse.Source(
                        l.label(),
                        l.chunk().filePath(),
                        l.chunk().startLine(),
                        l.chunk().endLine(),
                        githubUrl(prepared.owner(), prepared.name(), commitSha, l.chunk()),
                        citedSet.contains(l.label())))
                .toList();

        // An answer is grounded only when at least one citation survived the checks.
        boolean grounded = !citations.isEmpty();
        return new AskResponse(answerText, commitSha, citations, sources, grounded);
    }

    // Finds the chunk that carries a label. The label always exists, because we validated it.
    private static SearchHit findByLabel(List<LabeledChunk> labeled, String label) {
        return labeled.stream()
                .filter(l -> l.label().equals(label))
                .findFirst()
                .orElseThrow()
                .chunk();
    }

    // Builds a GitHub link to the lines, using the commit we indexed.
    private static String githubUrl(String owner, String name, String commitSha, SearchHit hit) {
        return "https://github.com/%s/%s/blob/%s/%s#L%d-L%d".formatted(
                owner, name, commitSha, hit.filePath(), hit.startLine(), hit.endLine());
    }

    // Sends one event to the browser. Wraps the checked exception so it can be used inside a lambda.
    private static void send(SseEmitter emitter, String eventName, Object data) {
        try {
            emitter.send(SseEmitter.event().name(eventName).data(data));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    // What prepare() hands to finish(): everything needed to build the final answer.
    // It is private, because only this class uses it.
    private record Prepared(
            String owner,
            String name,
            RepositoryStatus status,
            List<LabeledChunk> labeled,
            PromptBuilder.Prompt prompt
    ) {
    }
}
