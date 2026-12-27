package com.chat.service.controller;

import com.chat.service.dto.AskRequest;
import com.chat.service.dto.AskResponse;
import com.chat.service.service.AnswerService;
import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// Receives questions and hands them to AnswerService
@RestController
@RequestMapping("/api/chat")
public class ChatController {

    static final String USER_HEADER = "X-DevPilot-User";

    private final AnswerService answerService;

    // A small pool of background threads. Each question streams on one of them.
    private final ExecutorService pool = Executors.newFixedThreadPool(4);

    public ChatController(AnswerService answerService) {
        this.answerService = answerService;
    }

// ------ POST -> /api/chat/ask
    @PostMapping("/ask")
    public AskResponse ask(@RequestHeader(USER_HEADER) String userLogin, @Valid @RequestBody AskRequest request) {
        return answerService.ask(userLogin, request.githubOwner(), request.repoName(), request.question());
    }

// ------- POST -> /api/chat/ask/stream
    @PostMapping(value = "/ask/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter askStream(@RequestHeader(USER_HEADER) String userLogin,
                                @Valid @RequestBody AskRequest request) {
        SseEmitter emitter = new SseEmitter(300_000L); // five minutes is enough for a slow CPU answer
        pool.submit(() -> answerService.askStreaming(userLogin, request.githubOwner(),
                request.repoName(), request.question(), emitter));
        return emitter;
    }
}
