package com.capsule.agentkey.client;

import com.capsule.agentkey.config.ModelCapabilityProperties;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RE-02：模型能力注册表的判定规则。
 *
 * <p>锁定三条硬约束：已知模型按官方确认的元数据映射；未知模型只允许 AUTO；
 * 配置覆盖可新增或显式禁用，且优先级高于内置。
 */
class ModelCapabilityRegistryTest {

    private final ModelCapabilityRegistry registry = ModelCapabilityRegistry.defaults();

    @Test
    void 内置已知模型支持推理强度且映射正确() {
        ModelCapability cap = registry.lookup("deepseek-chat");
        assertTrue(cap.supportsReasoningEffort());
        assertEquals("reasoning_effort", cap.reasoningEffortParam());
        assertEquals("low", cap.nativeEffort("LOW").orElseThrow());
        assertEquals("medium", cap.nativeEffort("MEDIUM").orElseThrow());
        assertEquals("high", cap.nativeEffort("HIGH").orElseThrow());
    }

    @Test
    void 同家族后续模型按前缀命中() {
        ModelCapability cap = registry.lookup("deepseek-v4-flash");
        assertTrue(cap.supportsReasoningEffort());
        assertEquals("high", cap.nativeEffort("HIGH").orElseThrow());
    }

    @Test
    void 模型id忽略大小写() {
        ModelCapability cap = registry.lookup("DEEPSEEK-Reasoner");
        assertTrue(cap.supportsReasoningEffort());
        assertEquals("reasoning_effort", cap.reasoningEffortParam());
    }

    @Test
    void 未知模型只允许AUTO_绝不凭名字猜() {
        ModelCapability cap = registry.lookup("some-third-party-reasoner");
        assertFalse(cap.supportsReasoningEffort(), "未内置也未配置的模型必须视为不支持");
        assertTrue(cap.nativeEffort("HIGH").isEmpty());
    }

    @Test
    void 配置覆盖可新增模型能力() {
        ModelCapabilityProperties props = new ModelCapabilityProperties();
        ModelCapabilityProperties.Override entry = new ModelCapabilityProperties.Override();
        entry.setReasoningEffortParam("reasoning_effort");
        entry.setEffortMap(Map.of("LOW", "low", "MEDIUM", "medium", "HIGH", "high"));
        props.getOverrides().put("my-reasoning-model", entry);

        ModelCapabilityRegistry withOverride = new ModelCapabilityRegistry(props);
        ModelCapability cap = withOverride.lookup("my-reasoning-model");
        assertTrue(cap.supportsReasoningEffort());
        assertEquals("high", cap.nativeEffort("HIGH").orElseThrow());
    }

    @Test
    void 配置覆盖可用空参数显式禁用内置模型() {
        ModelCapabilityProperties props = new ModelCapabilityProperties();
        ModelCapabilityProperties.Override entry = new ModelCapabilityProperties.Override();
        entry.setReasoningEffortParam(""); // 空表示不支持
        props.getOverrides().put("deepseek-chat", entry);

        ModelCapabilityRegistry withOverride = new ModelCapabilityRegistry(props);
        assertFalse(withOverride.lookup("deepseek-chat").supportsReasoningEffort(),
                "覆盖应优先于内置，空参数即显式声明不支持");
    }

    @Test
    void 线路参数推导与发送规则一致() {
        ModelCapabilityRegistry.EffortWire high = registry.reasoningEffortWire("deepseek-chat", "high").orElseThrow();
        assertEquals("reasoning_effort", high.parameter());
        assertEquals("high", high.value());

        // 自动档本就不发参数，不能记录成某个具体档位
        assertTrue(registry.reasoningEffortWire("deepseek-chat", "AUTO").isEmpty());
        assertTrue(registry.reasoningEffortWire("deepseek-chat", null).isEmpty());
        assertTrue(registry.reasoningEffortWire("some-third-party-model", "HIGH").isEmpty(),
                "不支持的模型不能凭空记录一个没发出去的参数");
    }

    @Test
    void 调用选项的AUTO语义() {
        assertFalse(ModelCallOptions.none().effortSpecified());
        assertFalse(new ModelCallOptions(null).effortSpecified());
        assertEquals(ModelCallOptions.AUTO, new ModelCallOptions(null).effectiveEffort());

        assertTrue(ModelCallOptions.ofEffort("HIGH").effortSpecified());
        assertEquals("HIGH", ModelCallOptions.ofEffort("HIGH").effectiveEffort());
    }
}
