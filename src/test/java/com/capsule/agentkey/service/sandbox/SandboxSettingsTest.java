package com.capsule.agentkey.service.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-1：沙箱档位的配置与对外文案 */
class SandboxSettingsTest {

    @Test
    void full档不标注沙箱() {
        SandboxSettings settings = new SandboxSettings("full", false, "auto");

        assertEquals(SandboxTier.FULL, settings.tier());
        assertFalse(settings.enforced());
        assertNull(settings.commandNote(), "full 档不应给审批卡片加沙箱标注");
        assertEquals("", settings.toolHint(), "full 档不应改变工具描述");
        assertTrue(settings.describe().contains("完全放开"));
    }

    @Test
    void 工作区可写档标注未强制与断网() {
        SandboxSettings settings = new SandboxSettings("workspace-write", false, "auto");

        assertEquals(SandboxTier.WORKSPACE_WRITE, settings.tier());
        assertFalse(settings.enforced(), "P2-2 之前隔离不生效");
        String note = settings.commandNote();
        assertTrue(note.contains("工作区可写"), note);
        assertTrue(note.contains("未强制"), note);
        assertTrue(note.contains("网络关闭"), note);

        String hint = settings.toolHint();
        assertTrue(hint.contains("沙箱档位"), hint);
        assertTrue(hint.contains("隔离尚未生效"), hint);
    }

    @Test
    void 只读档与允许联网的文案区分() {
        SandboxSettings settings = new SandboxSettings("read-only", true, "appcontainer");

        assertTrue(settings.commandNote().contains("只读"));
        assertTrue(settings.commandNote().contains("允许联网"));
        assertTrue(settings.toolHint().contains("可联网"));
        assertEquals("appcontainer", settings.windowsLauncher());
    }

    @Test
    void 空白启动器回落auto() {
        assertEquals("auto", new SandboxSettings("full", false, " ").windowsLauncher());
    }
}
