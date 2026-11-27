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
