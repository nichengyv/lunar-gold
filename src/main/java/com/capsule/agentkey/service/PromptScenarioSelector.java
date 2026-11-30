package com.capsule.agentkey.service;

import com.capsule.agentkey.config.AgentPromptProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;

/**
 * 按本轮请求特征选择系统提示词场景。
 *
 * <p>此前所有请求都套用 coding 提示词，纯知识问答也会被“修改文件 / 验证 / 计划”的规则约束，
 * 容易把历史任务当成本轮任务，并在回答末尾输出与问题无关的“未验证”说明。
 * 判定保持简单可解释：
 * <ul>
 *   <li>没有绑定工作区 → 只能问答，用 qa；</li>
 *   <li>有工作区且问题里出现代码/文件/执行等意图 → 用 coding；</li>
 *   <li>其余按问答处理。</li>
 * </ul>
 * 判定只影响提示词，不改变工具权限，误判也不会让可执行的工具消失。
 *
 * <p>R8e 二期：意图词表与总开关外置到 {@link AgentPromptProperties}，可在不重新部署的情况下
 * 校准或一键回退（关闭后全部走 coding，等同 R8e 之前）。
 */
@Component
public final class PromptScenarioSelector {

    public static final String CODING = "coding";
    public static final String QA = "qa";

    /** 配置未注入或词表为空时的内置默认词表，保证测试与降级路径行为确定 */
    private static final List<String> DEFAULT_HINTS = List.of(
            "代码", "文件", "项目", "目录", "路径", "仓库", "模块", "函数", "方法", "类", "接口",
            "编译", "构建", "测试", "运行", "命令", "终端", "报错", "异常", "日志", "依赖",
            "修复", "重构", "实现", "新增", "删除", "修改", "编辑", "读取", "搜索", "排查",
            "配置", "脚本", "部署", "数据库", "接口文档",
            // P0-2c：续做类指令与代码工件引用。此前「继续最初任务，只处理 Goal61 至 Goal65」
            // 一个词表词都不含，被判成 qa，连带关闭了任务态注入，跨轮欠账被静默丢弃。
            "继续", "接着", "续做",
            "git", "bug", "api", "sql", "json", "yaml", "docker",
            "goal", "task.md", "update_plan", ".java", ".md", ".ts", ".py"
    );

    /**
     * 明确的闲聊/知识问答信号：命中才判 qa。
     *
     * <p>11-30 实测：绑定工作区后按「命中 coding 词才 coding，否则 qa」的旧规则，
     * 「处理 Unit26 至 Unit30，不要重做旧区间」这类任务指令一个词表词都不含，
     * 被判成 qa；而 qa 的 system prompt 明确「不涉及工作区修改」，模型于是拒绝执行整轮，
     * 该区间永久缺失——误判不是「只影响文案」，它直接改变了模型行为。
     */
    private static final List<String> DEFAULT_QA_HINTS = List.of(
            "什么是", "是什么", "为什么", "怎么理解", "解释一下", "讲一下", "介绍一下",
            "你好", "您好", "谢谢", "翻译", "天气", "闲聊"
    );

    private final boolean enabled;
    private final List<String> codingHints;
    private final List<String> qaHints;
    /**
     * 绑定了工作区且使用内置词表时，没有命中任何信号也按 coding 处理。
     *
     * <p>反向默认的理由：有工作区的会话里，识别不出任务动词的短指令（「处理 Unit26 至 Unit30」）
     * 更可能是任务而不是闲聊；判成 qa 会让模型拒绝改文件，判成 coding 最多只是文案不贴合。
     * 自定义 coding 词表时保持旧语义（命中才 coding），避免改变配置方的预期。
     */
    private final boolean codingByDefault;

    public PromptScenarioSelector() {
        this(null);
    }

    @Autowired
    public PromptScenarioSelector(AgentPromptProperties properties) {
        AgentPromptProperties.ScenarioDetect detect =
                properties == null ? null : properties.getScenarioDetect();
        if (detect == null) {
            this.enabled = true;
            this.codingHints = DEFAULT_HINTS;
            this.qaHints = DEFAULT_QA_HINTS;
            this.codingByDefault = true;
            return;
        }
        this.enabled = detect.isEnabled();
        List<String> configured = detect.getCodingHints();
        this.codingHints = (configured == null || configured.isEmpty()) ? DEFAULT_HINTS : List.copyOf(configured);
        this.qaHints = DEFAULT_QA_HINTS;
        // 配置方显式给了词表 → 保留「命中才 coding」的旧语义
        this.codingByDefault = configured == null || configured.isEmpty();
    }

    /**
     * @param prompt        本轮用户输入
     * @param workspacePath 当前项目绑定的工作区；为空表示没有可改代码的工作区
     * @return 生效的提示词场景，取值 {@link #CODING} 或 {@link #QA}
     */
    public String select(String prompt, String workspacePath) {
        if (!enabled) {
            return CODING;
        }
        if (workspacePath == null || workspacePath.isBlank()) {
            return QA;
        }
        if (prompt == null || prompt.isBlank()) {
            return QA;
        }
        String text = prompt.toLowerCase(Locale.ROOT);
        for (String hint : codingHints) {
            if (text.contains(hint)) {
                return CODING;
            }
        }
        for (String hint : qaHints) {
            if (text.contains(hint)) {
                return QA;
            }
        }
        return codingByDefault ? CODING : QA;
    }
}
