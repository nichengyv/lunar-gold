package com.capsule.agentkey.eval.selfknowledge;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;
import com.capsule.agentkey.service.selfknowledge.SelfFactStore;
import com.capsule.agentkey.service.selfknowledge.extraction.SelfFactExtractor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.observation.ObservationRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;

import java.util.ArrayList;
import java.util.List;

/**
 * M5-04：真实模型答案提供器。
 *
 * <p>只在显式开启 live 评测时构造；普通 mvn test 不会调用模型。
 * 模型必须输出 JSON：<code>{"answer":"...","evidence":["..."]}</code>，解析失败时保留原文并清空证据。
 */
public final class RealSelfKnowledgeAnswerProvider implements SelfKnowledgeAnswerProvider {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ChatClient chatClient;
    private final String factsContext;

    public RealSelfKnowledgeAnswerProvider(ChatModel chatModel) {
        this(chatModel, loadFactsContext());
    }

    public RealSelfKnowledgeAnswerProvider(ChatModel chatModel, String factsContext) {
        this.chatClient = ChatClient.builder(chatModel).build();
        this.factsContext = factsContext;
    }

    public static RealSelfKnowledgeAnswerProvider fromEnv() {
        Config config = loadConfig();
        String apiKey = config.apiKey();
        String baseUrl = config.baseUrl();
        String model = config.model();
        ChatModel chatModel = OpenAiChatModel.builder()
                .options(OpenAiChatOptions.builder()
                        .model(model)
                        .apiKey(apiKey)
                        .baseUrl(baseUrl.replaceAll("/+$", ""))
                        .build())
                .observationRegistry(ObservationRegistry.NOOP)
                .build();
        return new RealSelfKnowledgeAnswerProvider(chatModel);
    }

    @Override
    public SelfKnowledgeAnswer answer(SelfKnowledgeQuestion question) {
        String system = """
                你是项目代码审计助手，只根据下面提供的项目事实清单回答。
                必须输出一个 JSON 对象，不要 Markdown 代码块，不要额外解释。
                JSON 格式固定为：{"answer":"中文回答","evidence":["相对仓库根目录的源码或文档路径"]}。
                evidence 必须直接引用事实清单里的 path；如果事实清单不足以回答，请在 answer 中说明不确定，evidence 为空数组。
                """;
        String user = "项目事实清单：\n" + factsContext + "\n\n问题：" + question.question();
        String raw = chatClient.prompt()
                .system(system)
                .user(user)
                .call()
                .content();
        return parse(raw);
    }

    private record Config(String apiKey, String baseUrl, String model) {}

    private static Config loadConfig() {
        String apiKeyFile = System.getProperty("selfknowledge.apiKeyFile");
        if (apiKeyFile != null && !apiKeyFile.isBlank()) {
            try {
                java.util.List<String> lines = Files.readAllLines(Path.of(apiKeyFile)).stream()
                        .map(String::trim)
                        .map(RealSelfKnowledgeAnswerProvider::stripLabel)
                        .filter(line -> !line.isBlank())
                        .toList();
                if (lines.isEmpty()) {
                    throw new IllegalStateException("selfknowledge.apiKeyFile 为空: " + apiKeyFile);
                }
                String apiKey = lines.get(0);
                String model = lines.size() > 1 ? lines.get(1) : propertyOrEnvOrDefault("selfknowledge.model", "LUNARGOLD_EVAL_MODEL", "deepseek-chat");
                String baseUrl = lines.size() > 2 ? lines.get(2) : propertyOrEnvOrDefault("selfknowledge.baseUrl", "LUNARGOLD_EVAL_BASE_URL", "https://api.deepseek.com");
                return new Config(apiKey, baseUrl, model);
            } catch (Exception ex) {
                throw new IllegalStateException("读取 selfknowledge.apiKeyFile 失败: " + apiKeyFile, ex);
            }
        }
        return new Config(
                requireEnv("LUNARGOLD_EVAL_API_KEY"),
                propertyOrEnvOrDefault("selfknowledge.baseUrl", "LUNARGOLD_EVAL_BASE_URL", "https://api.deepseek.com"),
                propertyOrEnvOrDefault("selfknowledge.model", "LUNARGOLD_EVAL_MODEL", "deepseek-chat")
        );
    }

    private static String propertyOrEnvOrDefault(String propertyName, String envName, String defaultValue) {
        String property = System.getProperty(propertyName);
        if (property != null && !property.isBlank()) {
            return property;
        }
        return envOrDefault(envName, defaultValue);
    }

    private static String stripLabel(String line) {
        int colon = line.indexOf(':');
        int fullWidthColon = line.indexOf('：');
        int separator = -1;
        if (colon >= 0 && fullWidthColon >= 0) {
            separator = Math.min(colon, fullWidthColon);
        } else if (colon >= 0) {
            separator = colon;
        } else if (fullWidthColon >= 0) {
            separator = fullWidthColon;
        }
        return separator >= 0 ? line.substring(separator + 1).trim() : line;
    }

    private static String loadFactsContext() {
        try {
            java.util.List<SelfFactClaim> claims;
            if (Boolean.getBoolean("selfknowledge.useAutoFacts")) {
                String repoRoot = System.getProperty("selfknowledge.repoRoot", ".");
                claims = new SelfFactExtractor().extract(Path.of(repoRoot)).claims();
            } else {
                claims = new SelfFactStore(MAPPER).loadClaims();
            }
            return MAPPER.writeValueAsString(claims);
        } catch (Exception ex) {
            throw new IllegalStateException("加载自我事实清单失败", ex);
        }
    }

    static SelfKnowledgeAnswer parse(String raw) {
        String text = raw == null ? "" : raw.trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return new SelfKnowledgeAnswer(text, List.of());
        }
        try {
            JsonNode node = MAPPER.readTree(text.substring(start, end + 1));
            String answer = node.path("answer").asText(text);
            List<String> evidence = new ArrayList<>();
            for (JsonNode item : node.path("evidence")) {
                evidence.add(item.asText());
            }
            return new SelfKnowledgeAnswer(answer, evidence);
        } catch (Exception ex) {
            return new SelfKnowledgeAnswer(text, List.of());
        }
    }

    private static String requireEnv(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name + "，真实模型评测不会自动运行");
        }
        return value;
    }

    private static String envOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }
}
