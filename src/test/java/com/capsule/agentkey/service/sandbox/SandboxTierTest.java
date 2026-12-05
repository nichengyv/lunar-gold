package com.capsule.agentkey.service.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-1：沙箱档位的解析与语义 */
class SandboxTierTest {

    @Test
    void 常见写法都归一化到同一个档位() {
        assertEquals(SandboxTier.READ_ONLY, SandboxTier.from("read-only"));
        assertEquals(SandboxTier.READ_ONLY, SandboxTier.from("  READ_ONLY "));
        assertEquals(SandboxTier.WORKSPACE_WRITE, SandboxTier.from("workspace-write"));
        assertEquals(SandboxTier.WORKSPACE_WRITE, SandboxTier.from("Workspace_Write"));
        assertEquals(SandboxTier.FULL, SandboxTier.from("danger-full-access"));
    }

    @Test
    void 空白与未知值回落完全放开() {
        // 档位写错时不静默收紧：否则用户会以为「构建突然坏了」
        assertEquals(SandboxTier.FULL, SandboxTier.from(null));
        assertEquals(SandboxTier.FULL, SandboxTier.from("   "));
        assertEquals(SandboxTier.FULL, SandboxTier.from("sandboxed"));
    }

    @Test
    void 只有full不声明隔离() {
        assertTrue(SandboxTier.READ_ONLY.isolates());
        assertTrue(SandboxTier.WORKSPACE_WRITE.isolates());
        assertFalse(SandboxTier.FULL.isolates());
    }

    @Test
    void 配置名与展示名分开() {
        assertEquals("workspace-write", SandboxTier.WORKSPACE_WRITE.wireName());
        assertEquals("工作区可写", SandboxTier.WORKSPACE_WRITE.label());
    }
}
