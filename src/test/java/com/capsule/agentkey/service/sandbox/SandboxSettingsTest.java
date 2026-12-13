package com.capsule.agentkey.service.sandbox;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 沙箱文案：只声明进程级防护，不宣称文件隔离 */
class SandboxSettingsTest {

    private final SandboxSettings settings = new SandboxSettings();

    @Test
    void 审批卡片只标注进程级防护() {
        String note = settings.commandNote();
        assertTrue(note.contains("进程级防护"), note);
        assertTrue(note.contains("无文件隔离"), note);
    }

    @Test
    void 工具说明不宣称文件隔离() {
        String hint = settings.toolHint();
        assertTrue(hint.contains("进程级防护"), hint);
        assertTrue(hint.contains("不做文件隔离"), hint);
        assertTrue(hint.contains("审批"), hint);
    }

    @Test
    void 启动日志描述进程级防护() {
        String describe = settings.describe();
        assertTrue(describe.contains("Job Object"), describe);
        assertTrue(describe.contains("不做文件隔离"), describe);
        assertFalse(describe.contains("已强制"), describe);
    }
}
