package demo.sdlc;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaJsonOutputFormat;
import com.anthropic.models.beta.messages.BetaMessage;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import demo.orchestrator.Stage;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * An agent backed by Claude. It makes one streamed request per attempt and returns either text or
 * a file bundle. It has no tools and no file access: everything it may see is in the prompt, and
 * everything it produces is checked by the stage's gates before it is used.
 */
final class ClaudeAgent implements Stage.Agent {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long MAX_TOKENS = 64_000;

    /** {"files":[{"path": "...", "content": "..."}]} */
    private static final Map<String, Object> FILES_SCHEMA = Map.of(
            "type", "object",
            "additionalProperties", false,
            "required", List.of("files"),
            "properties", Map.of("files", Map.of(
                    "type", "array",
                    "items", Map.of(
                            "type", "object",
                            "additionalProperties", false,
                            "required", List.of("path", "content"),
                            "properties", Map.of("path", Map.of("type", "string"),
                                    "content", Map.of("type", "string"))))));

    private final AnthropicClient client;
    private final String model;
    private final String system;
    private final Function<Stage.Inputs, String> prompt;
    private final boolean files;
    private final Feedback feedback;

    ClaudeAgent(AnthropicClient client, String model, String system, Function<Stage.Inputs, String> prompt,
                boolean files, Feedback feedback) {
        this.client = client;
        this.model = model;
        this.system = system;
        this.prompt = prompt;
        this.files = files;
        this.feedback = feedback;
    }

    @Override
    public String execute(Stage.Inputs inputs) throws Exception {
        String user = prompt.apply(inputs);
        String rejected = feedback.take();
        if (!rejected.isEmpty()) {
            user += "\n\nYour previous answer was rejected by an automated check. Fix exactly this and "
                    + "return the complete answer again:\n" + rejected;
        }

        var config = BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.HIGH);
        if (files) {
            config.format(BetaJsonOutputFormat.builder()
                    .schema(BetaJsonOutputFormat.Schema.builder()
                            .putAllAdditionalProperties(FILES_SCHEMA.entrySet().stream().collect(
                                    java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> JsonValue.from(e.getValue()))))
                            .build())
                    .build());
        }
        var params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(MAX_TOKENS)
                .system(system)
                .addUserMessage(user)
                .outputConfig(config.build())
                // If a safety classifier declines the request, the API retries it on a fallback model.
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .fallbacksDefault()
                .build();

        var accumulator = BetaMessageAccumulator.create();
        try (var stream = client.beta().messages().createStreaming(params)) {
            stream.stream().forEach(accumulator::accumulate);
        }
        BetaMessage message = accumulator.message();
        String stop = message.stopReason().map(reason -> reason.asString()).orElse("unknown");
        if (!stop.equals("end_turn")) {
            throw new IllegalStateException("model stopped with " + stop);
        }
        var text = new StringBuilder();
        message.content().forEach(block -> block.text().ifPresent(t -> text.append(t.text())));
        return files ? toBundle(text.toString()) : text.toString().strip();
    }

    private static String toBundle(String json) throws Exception {
        JsonNode root = JSON.readTree(json);
        var out = new TreeMap<String, String>();
        for (JsonNode file : root.path("files")) {
            out.put(file.path("path").asText(), file.path("content").asText());
        }
        return Bundle.toJson(out);
    }
}
