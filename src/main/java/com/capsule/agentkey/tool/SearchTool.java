//联网搜索工具（Tavily + DuckDuckGo 降级）
package com.capsule.agentkey.tool;

import com.capsule.agentkey.service.WebSearchSettingsService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 联网搜索工具：基于 Tavily API（国内访问可能超时，建议配置代理或替换为必应搜索）
 * 未配置 tavily.api.key 时，工具不会生效，避免调用超时卡死
 */
@Component
@Slf4j
public class SearchTool implements BaseTool {

    private static final OkHttpClient HTTP_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WebSearchSettingsService webSearchSettingsService;

    public SearchTool(WebSearchSettingsService webSearchSettingsService) {
        this.webSearchSettingsService = webSearchSettingsService;
    }

    @Override
    public String getName() {
        return "web_search";
    }

    /** P5-08：只读，可与其他连续只读调用并发 */
    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public String getDescription() {
        return "联网搜索实时信息。当你需要获取最新新闻、当前事件、实时数据、或不确定的知识时，使用此工具。"
                + "支持中文和英文搜索。返回搜索结果摘要和来源链接。"
                + "需要用户先在设置中开启联网搜索并配置 Tavily Key；未开启时本工具不会出现。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> properties = new HashMap<>();

        Map<String, Object> queryProp = new HashMap<>();
        queryProp.put("type", "string");
        queryProp.put("description", "搜索关键词，建议用简洁准确的自然语言描述，如'2026年8月北京天气'");
        properties.put("query", queryProp);

        Map<String, Object> maxResultsProp = new HashMap<>();
        maxResultsProp.put("type", "integer");
        maxResultsProp.put("description", "返回结果数量，默认3，最大10");
        properties.put("max_results", maxResultsProp);

        schema.put("properties", properties);
        schema.put("required", new String[]{"query"});
        return schema;
    }

    /**
     * 是否有可用 Key（用户 Key 或配置兜底）。仅用于降级判断，不代表联网开关已开启。
     */
    public boolean isAvailable() {
        WorkspaceContext ctx = WorkspaceContext.get();
        return webSearchSettingsService.state(ctx == null ? null : ctx.userId()).keyConfigured();
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        WorkspaceContext ctx = WorkspaceContext.get();
        Long userId = ctx == null ? null : ctx.userId();
        String apiKey = webSearchSettingsService.resolveKey(userId);
        if (apiKey == null || apiKey.isBlank()) {
            return ToolResult.fail("联网搜索未配置 Tavily Key，请在 设置 → 模型服务 添加 TAVILY Key 并开启联网搜索");
        }

        long start = System.currentTimeMillis();
        String query = arguments.path("query").asText();
        int maxResults = arguments.path("max_results").asInt(3);
        if (maxResults > 10) {
            maxResults = 10;
        }

        if (query == null || query.trim().isEmpty()) {
            return ToolResult.fail("搜索关键词不能为空");
        }

        return searchByTavily(apiKey, query, maxResults, start);
    }

    private static ToolResult searchByTavily(String apiKey, String query, int maxResults, long start) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("api_key", apiKey);
            body.put("query", query);
            body.put("max_results", maxResults);
            body.put("search_depth", "advanced");
            body.put("include_answer", true);
            body.put("include_domains", new ArrayList<>());
            body.put("exclude_domains", new ArrayList<>());

            // 给带时效关键词的查询加上 news topic 和天数限制，
            // 让 Tavily 优先返回近期结果（默认 general 常会混进综述/历史页面）
            String ql = query.toLowerCase();
            boolean temporal = ql.contains("最新") || ql.contains("最近") || ql.contains("本周")
                    || ql.contains("本周") || ql.contains("昨天") || ql.contains("今日")
                    || ql.contains("刚刚") || ql.contains("news") || ql.contains("latest")
                    || ql.contains("recent") || ql.contains("today") || ql.contains("yesterday");
            if (temporal) {
                body.put("topic", "news");
                body.put("days", 7);
            }

            Request request = new Request.Builder()
                    .url("https://api.tavily.com/search")
                    .post(RequestBody.create(
                            MAPPER.writeValueAsString(body),
                            MediaType.get("application/json; charset=utf-8")))
                    .build();

            try (Response response = HTTP_CLIENT.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    return ToolResult.fail("Tavily API 错误: HTTP " + response.code());
                }
                String respBody = response.body() != null ? response.body().string() : "";
                JsonNode root = MAPPER.readTree(respBody);

                //结果格式化（把tavily搜索接口返回的json转换为文字）
                StringBuilder sb = new StringBuilder();
                sb.append("【搜索关键词】").append(query).append("\n\n");

                //判断有没有answer总结字段，没有就跳有则跳过，有则拼接
                if (root.has("answer") && !root.path("answer").asText().isEmpty()) {
                    sb.append("【智能摘要】").append(root.path("answer").asText()).append("\n\n");
                }

                //root：最外层json对象
                sb.append("【搜索结果】\n");
                JsonNode results = root.path("results");

                //循环遍历每一天网页结果
                for (int i = 0; i < results.size(); i++) {
                    JsonNode r = results.get(i);
                    sb.append(i + 1).append(". ")
                            //title：网页标题   content：网页内容摘要   url：网页来源链接
                            .append(r.path("title").asText("无标题")).append("\n")
                            .append("   摘要: ").append(r.path("content").asText("无摘要")).append("\n")
                            .append("   来源: ").append(r.path("url").asText("无链接")).append("\n\n");
                }

                return ToolResult.ok(sb.toString(), System.currentTimeMillis() - start);
            }
        } catch (Exception e) {
            log.error("Tavily 搜索失败", e);
            return ToolResult.fail("搜索失败（国内网络可能无法访问 Tavily，建议配置代理或更换搜索引擎）: " + e.getMessage());
        }
    }
}