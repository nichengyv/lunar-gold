package com.capsule.agentkey.service.selfknowledge.extraction;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 基于关键字的事实抽取器。
 *
 * <p>用于把源码中能直接定位的关键实现约束转成事实。v1 只做确定性关键词命中，
 * 不做语义推断；命中后给出保守结论，并把证据绑定到首次出现的行号。
 */
public final class KeywordFactExtractor implements FileFactExtractor {

    private record KeywordRule(String keyword, String claim, double confidence) {
    }

    private static final List<KeywordRule> RULES = List.of(
            new KeywordRule("CompletionStatus",
                    "任务完成状态由 CompletionStatus 判定；Run 成功不等于任务完成，缺少验证证据时不能宣称完成。",
                    0.92),
            new KeywordRule("ToolApprovalRegistry",
                    "工具写操作审批档由 ToolApprovalRegistry 管理，决定执行前是否询问用户。",
                    0.9),
            new KeywordRule("ToolRegistry",
                    "内置工具由 ToolRegistry 注册与分发。",
                    0.9),
            new KeywordRule("Low IL",
                    "桌面端命令执行使用 Low IL 沙箱档限制写入范围；沙箱档与审批档相互独立，不能互相替代。",
                    0.9),
            new KeywordRule("low integrity",
                    "桌面端命令执行使用低完整性沙箱档限制写入范围；沙箱档与审批档相互独立，不能互相替代。",
                    0.9),
            new KeywordRule("fetch",
                    "前端流式接口通过 fetch + ReadableStream 读取响应体。",
                    0.88),
            new KeywordRule("EventSource",
                    "项目未直接使用原生 EventSource 接收 POST SSE，而是手动解析流式响应。",
                    0.85),
            new KeywordRule("run events",
                    "Run 事件会落库，可通过 run events 接口恢复历史事件。",
                    0.9),
            new KeywordRule("trace",
                    "运行链路通过 trace 记录，可用于恢复与追踪同一次运行。",
                    0.82),
            new KeywordRule("DbLifecycleManager",
                    "桌面端通过 sidecar 承载后端服务，使用本地 SQLite 文件库，并由 DbLifecycleManager 管理数据目录与数据库路径。",
                    0.92),
            new KeywordRule("AgentRunService",
                    "Run 事件由 AgentRunService 负责并落库保存，可通过 trace 与 run events 恢复。",
                    0.9),
            new KeywordRule("AgentChatController",
                    "聊天请求由 AgentChatController 接入，经 AgentRunService 创建运行状态，由 AgentOrchestrator 执行编排。",
                    0.9),
            new KeywordRule("SQLite",
                    "全环境数据存储统一使用 SQLite 单文件库。",
                    0.9),
            new KeywordRule("sidecar",
                    "桌面端通过 sidecar 进程承载后端服务。",
                    0.88),
            new KeywordRule("rollback",
                    "更新失败时通过回滚保护现有安装，不直接覆盖用户数据。",
                    0.9),
            new KeywordRule("backup",
                    "更新流程包含备份机制，用于失败恢复。",
                    0.88),
            new KeywordRule("ProviderCatalog",
                    "多模型供应商路由由 ProviderCatalog 管理。",
                    0.92),
            new KeywordRule("SpringAiAgentClient",
                    "SpringAiAgentClient 参与模型调用编排，并兼容 OpenAI 协议。",
                    0.88),
            new KeywordRule("OpenAI",
                    "模型调用兼容 OpenAI 协议，可接入多家 OpenAI 兼容服务商。",
                    0.85),
            new KeywordRule("DelegateSubtasksTool",
                    "子智能体委派由 DelegateSubtasksTool 实现，委派深度固定为 1，子 Run 有独立状态与验收。",
                    0.92),
            new KeywordRule("CommandService",
                    "命令执行由 CommandService 负责，同时受审批档和沙箱档约束。",
                    0.9),
            new KeywordRule("深度固定为 1",
                    "子智能体委派深度固定为 1，子 Run 有独立状态与验收。",
                    0.9),
            new KeywordRule("MethodCallGraphService",
                    "方法级调用图只保留了设计与部分实现，不能作为已全量启用的稳定生产能力对外宣称。",
                    0.88)
    );

    @Override
    public boolean supports(String relativePath) {
        String lower = relativePath.toLowerCase(Locale.ROOT);
        return lower.endsWith(".java") || lower.endsWith(".ts") || lower.endsWith(".vue")
                || lower.endsWith(".js") || lower.endsWith(".tsx");
    }

    @Override
    public List<SelfFactClaim> extract(String relativePath, String content, String fileHash) {
        List<SelfFactClaim> claims = new ArrayList<>();
        for (KeywordRule rule : RULES) {
            int index = indexOfKeyword(content, rule.keyword());
            if (index < 0) {
                continue;
            }
            String id = "auto-keyword-" + slug(rule.keyword()) + "-" + slug(relativePath);
            claims.add(FactClaimFactory.codeFact(id, rule.claim(), relativePath, lineOf(content, index), fileHash));
        }
        return claims;
    }

    private static int indexOfKeyword(String content, String keyword) {
        String lower = content.toLowerCase(Locale.ROOT);
        String target = keyword.toLowerCase(Locale.ROOT);
        return lower.indexOf(target);
    }

    private static String slug(String keyword) {
        return keyword.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
    }

    private static int lineOf(String content, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < content.length(); i++) {
            if (content.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }
}
