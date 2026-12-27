package com.chat.service.llm;

import static java.util.stream.Stream.generate;// The contract for "ask the chat model to write an answer".
// AnswerService depends on this interface, not on Ollama.
public interface LlmClient {

    String generate(
            String systemRules,   // instructions that control how the AI should respond
            String userMessage);  // the question plus the labeled code excerpts

    // Sends each piece of text to onToken as the model writes it, then returns the full text.
    default String stream(String systemRules, String userMessage, java.util.function.Consumer<String> onToken) {
        String text = generate(systemRules, userMessage);
        onToken.accept(text);
        return text;
    }
}
