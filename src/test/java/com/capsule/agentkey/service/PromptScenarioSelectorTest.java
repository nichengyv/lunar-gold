package com.capsule.agentkey.service;

import com.capsule.agentkey.config.AgentPromptProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * R8e：按请求特征选择提示词场景，保证知识问答不再套用编码交付规则；
 * 同时覆盖配置化的总开关与自定义意图词表。
 */
class PromptScenarioSelectorTest {

    private static final String WORKSPACE = "D:/workspace/demo";
    private final PromptScenarioSelector selector = new PromptScenarioSelector();

    @Test
    void knowledgeQuestionWithWorkspaceUsesQa() {
        assertEquals(PromptScenarioSelector.QA, selector.select("什么是高斯定理？", WORKSPACE));
    }

    @Test
    void codingIntentUsesCoding() {
        assertEquals(PromptScenarioSelector.CODING,
                selector.select("帮我修复登录接口的报错", WORKSPACE));
        assertEquals(PromptScenarioSelector.CODING,
                selector.select("把这次修改跑一遍测试", WORKSPACE));
    }

    /**
     * 11-30 L3 实测回归：这类区间指令不含任何词表词，旧规则判成 qa，
     * 模型据此拒绝修改工作区，整个 turn 空转、该区间永久缺失。
     */
    @Test
    void intervalTaskWithoutKeywordUsesCoding() {
        assertEquals(PromptScenarioSelector.CODING,
                selector.select("处理 Unit26 至 Unit30，不要重做旧区间；每次响应最多一个工具调用。", WORKSPACE));
        assertEquals(PromptScenarioSelector.CODING,
                selector.select("处理适配器 16 至 20，不要重做旧区间", WORKSPACE));
    }

    /** 反向默认不能吞掉真正的问答：明确问答信号仍然判 qa */
    @Test
    void explicitQuestionSignalStillUsesQa() {
        assertEquals(PromptScenarioSelector.QA, selector.select("这是什么", WORKSPACE));
        assertEquals(PromptScenarioSelector.QA, selector.select("为什么这里会失败", WORKSPACE));
    }

    @Test
    void continuationAndArtifactReferencesUseCoding() {
        assertEquals(PromptScenarioSelector.CODING,
                selector.select("继续最初任务，只处理 Goal61 至 Goal65", WORKSPACE));
        assertEquals(PromptScenarioSelector.CODING,
                selector.select("接着上一轮的进度往下做", WORKSPACE));
        assertEquals(PromptScenarioSelector.CODING,
                selector.select("帮我看看 README.md 里写了什么", WORKSPACE));
    }

    @Test
    void noWorkspaceAlwaysUsesQa() {
        assertEquals(PromptScenarioSelector.QA, selector.select("修改项目里的配置文件", null));
        assertEquals(PromptScenarioSelector.QA, selector.select("修改项目里的配置文件", "  "));
    }

    @Test
    void emptyPromptUsesQa() {
        assertEquals(PromptScenarioSelector.QA, selector.select("", WORKSPACE));
        assertEquals(PromptScenarioSelector.QA, selector.select(null, WORKSPACE));
    }

    @Test
    void disabledConfigForcesCodingEvenWithoutWorkspace() {
        AgentPromptProperties props = new AgentPromptProperties();
        props.getScenarioDetect().setEnabled(false);

        PromptScenarioSelector disabled = new PromptScenarioSelector(props);

        assertEquals(PromptScenarioSelector.CODING, disabled.select("什么是高斯定理？", null));
    }

    @Test
    void customHintsOverrideDefaults() {
        AgentPromptProperties props = new AgentPromptProperties();
        props.getScenarioDetect().setCodingHints(List.of("食谱"));

        PromptScenarioSelector custom = new PromptScenarioSelector(props);

        // 默认词表不再生效：含"修复"的提问不会被判为 coding
        assertEquals(PromptScenarioSelector.QA, custom.select("帮我修复登录接口", WORKSPACE));
        // 自定义词生效
        assertEquals(PromptScenarioSelector.CODING, custom.select("给我一份食谱", WORKSPACE));
    }
}
