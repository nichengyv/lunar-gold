package com.capsule.agentkey.agent.run;

import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * R4 / P7-08：无进展检测的渐进式恢复契约。
 *
 * <p>锁定三件事：重复调用与失败在停止前给出两级 nudge 和一轮自救窗口；
 * 诊断 / 验证 / 停滞在既有阈值前插入 nudge，阈值本身不变；任何进展都会清零计数。
 */
class LoopGuardTest {

    @Test
    void 重复调用先软提示再严重提示最后才停止() {
        LoopGuard guard = new LoopGuard(3, 4);

        assertTrue(guard.onToolCall("read_file", "{\"path\":\"a.txt\"}").firstOccurrence());
        assertTrue(guard.onToolCall("read_file", "{\"path\":\"a.txt\"}").isNudge());

        LoopGuard.Signal critical = guard.onToolCall("read_file", "{\"path\":\"a.txt\"}");
        assertTrue(critical.isNudge());
        assertTrue(critical.message().contains("【重要】"));

        LoopGuard.Signal stop = guard.onToolCall("read_file", "{\"path\":\"a.txt\"}");
        assertTrue(stop.isStop());
        assertEquals("REPEATED_TOOL_CALL", stop.reason());
        assertEquals(4, stop.count());
    }

    @Test
    void 参数顺序不同仍视为同一次调用() {
        LoopGuard guard = new LoopGuard(3, 4);

        guard.onToolCall("search_files", "{\"pattern\":\"x\",\"path\":\"src\"}");
        LoopGuard.Signal signal = guard.onToolCall("search_files", "{\"path\":\"src\",\"pattern\":\"x\"}");

        assertTrue(signal.isNudge(), "按 key 排序后语义相同，应计入重复");
    }

    @Test
    void 切换到不同调用后重新计数() {
        LoopGuard guard = new LoopGuard(3, 4);
        guard.onToolCall("read_file", "{\"path\":\"a.txt\"}");
        assertTrue(guard.onToolCall("read_file", "{\"path\":\"a.txt\"}").isNudge());

        LoopGuard.Signal different = guard.onToolCall("read_file", "{\"path\":\"b.txt\"}");
        assertTrue(different.firstOccurrence());
        assertEquals(LoopGuard.Kind.NONE, different.kind());
    }

    @Test
    void 交替调用不重复计数但不再算新进展() {
        LoopGuard guard = new LoopGuard(3, 4);
        String a = "{\"path\":\"a.txt\"}";
        String b = "{\"path\":\"b.txt\"}";

        assertTrue(guard.onToolCall("read_file", a).firstOccurrence());
        assertTrue(guard.onToolCall("read_file", b).firstOccurrence());
        assertFalse(guard.onToolCall("read_file", a).firstOccurrence(),
                "A/B/A 的第三次 A 不是新签名，应计入停滞而不是进展");
        assertFalse(guard.onToolCall("read_file", b).firstOccurrence());
    }

    @Test
    void 连续失败同样保留一轮自救窗口() {
        LoopGuard guard = new LoopGuard(3, 4);

        assertEquals(LoopGuard.Kind.NONE, guard.onFailure("write_file", "permission denied").kind());
        assertTrue(guard.onFailure("write_file", "permission denied").isNudge());
        assertTrue(guard.onFailure("write_file", "permission denied").isNudge());
        LoopGuard.Signal stop = guard.onFailure("write_file", "permission denied");
        assertTrue(stop.isStop());
        assertEquals("REPEATED_FAILURE", stop.reason());
    }

    @Test
    void 工具成功后失败连击清零() {
        LoopGuard guard = new LoopGuard(3, 4);
        guard.onFailure("write_file", "boom");
        guard.onFailure("write_file", "boom");
        guard.onToolSuccess();

        assertEquals(LoopGuard.Kind.NONE, guard.onFailure("write_file", "boom").kind(),
                "成功之后旧失败不应继续累计");
    }

    @Test
    void 相同诊断在停止前一轮提示() {
        LoopGuard guard = new LoopGuard(3, 4);

        assertEquals(LoopGuard.Kind.NONE, guard.onDiagnostics("fp-1", "A.java:10").kind());
        assertTrue(guard.onDiagnostics("fp-1", "A.java:10").isNudge());
        LoopGuard.Signal stop = guard.onDiagnostics("fp-1", "A.java:10");
        assertTrue(stop.isStop());
        assertEquals("REPEATED_DIAGNOSTICS", stop.reason());

        assertEquals(LoopGuard.Kind.NONE, guard.onDiagnostics(null, null).kind());
        assertEquals(LoopGuard.Kind.NONE, guard.onDiagnostics("fp-1", "A.java:10").kind(),
                "诊断恢复后重新计数");
    }

    @Test
    void 相同验证失败在停止前一轮提示() {
        LoopGuard guard = new LoopGuard(3, 4);

        assertEquals(LoopGuard.Kind.NONE, guard.onVerifyFailure("vf-1", "mvn test").kind());
        assertTrue(guard.onVerifyFailure("vf-1", "mvn test").isNudge());
        LoopGuard.Signal stop = guard.onVerifyFailure("vf-1", "mvn test");
        assertTrue(stop.isStop());
        assertEquals("REPEATED_VERIFY_FAILURE", stop.reason());
    }

    @Test
    void 不同验证失败指纹不会触发停止_持续修复尝试应被允许() {
        LoopGuard guard = new LoopGuard(3, 4);
        // ed017aa 之后：验证失败不再立即终止运行。fingerprint 每次变化代表模型在尝试不同修复、
        // 错误在移动，属于有进展，LoopGuard 不应误停——终止权交给轮次预算与停滞检测。
        for (int i = 1; i <= 6; i++) {
            LoopGuard.Signal signal = guard.onVerifyFailure("vf-err-" + i, "Err.java:" + i);
            assertEquals(LoopGuard.Kind.NONE, signal.kind(),
                    "第 " + i + " 次不同指纹的验证失败不应触发停止");
            assertFalse(signal.isStop());
        }
    }

    @Test
    void 停滞轮次在阈值前提示_进展会清零() {
        LoopGuard guard = new LoopGuard(3, 4);

        assertEquals(LoopGuard.Kind.NONE, guard.onRoundEnd(false).kind());
        assertEquals(LoopGuard.Kind.NONE, guard.onRoundEnd(false).kind());
        assertTrue(guard.onRoundEnd(false).isNudge());
        LoopGuard.Signal stop = guard.onRoundEnd(false);
        assertTrue(stop.isStop());
        assertEquals("STAGNANT_ROUNDS", stop.reason());
        assertEquals(4, stop.stagnantRounds());

        assertTrue(guard.onRoundEnd(true).kind() == LoopGuard.Kind.NONE);
        assertEquals(0, guard.stagnantRounds());
    }

    @Test
    void 压缩后同一文件重读重新计数不再误判为翻页试探() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 0; i < 3; i++) {
            guard.onToolCall("read_file", "{\"path\":\"/a.java\",\"offset\":" + i + "}");
        }
        guard.onCompactedReadPaths(Set.of("/a.java"));

        for (int i = 3; i < 10; i++) {
            LoopGuard.Signal signal = guard.onToolCall(
                    "read_file", "{\"path\":\"/a.java\",\"offset\":" + i + "}");
            assertFalse(signal.isStop(),
                    "压缩把该文件原文移出窗口后，第 " + (i - 2) + " 次重读不应触发停止");
        }
    }

    @Test
    void 未发生压缩时同一文件累计八次仍会停止() {
        LoopGuard guard = new LoopGuard(3, 4);
        LoopGuard.Signal stop = null;
        for (int i = 0; i < 8; i++) {
            stop = guard.onToolCall("read_file", "{\"path\":\"/a.java\",\"offset\":" + i + "}");
        }
        assertNotNull(stop);
        assertTrue(stop.isStop());
        assertEquals("REPEATED_FILE_READ", stop.reason());
        assertEquals(8, stop.count());
    }

    @Test
    void 反复被压缩丢失时每次重读都宽恕不累计到八次() {
        LoopGuard guard = new LoopGuard(3, 4);
        int offset = 0;
        for (int round = 0; round < 6; round++) {
            for (int i = 0; i < 3; i++) {
                LoopGuard.Signal signal = guard.onToolCall(
                        "read_file", "{\"path\":\"/a.java\",\"offset\":" + (offset++) + "}");
                assertFalse(signal.isStop(), "第 " + round + " 轮压缩丢失后的重读不应触发停止");
            }
            guard.onCompactedReadPaths(Set.of("/a.java"));
        }
    }

    @Test
    void 压缩宽恕只对下一次重读生效() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 0; i < 3; i++) {
            guard.onToolCall("read_file", "{\"path\":\"/a.java\",\"offset\":" + i + "}");
        }
        guard.onCompactedReadPaths(Set.of("/a.java"));

        assertFalse(guard.onToolCall("read_file", "{\"path\":\"/a.java\",\"offset\":10}").isStop(),
                "压缩丢失后的第一次重读应被宽恕");

        LoopGuard.Signal stop = null;
        for (int i = 0; i < 8; i++) {
            LoopGuard.Signal signal = guard.onToolCall(
                    "read_file", "{\"path\":\"/a.java\",\"offset\":" + (20 + i) + "}");
            if (signal.isStop()) {
                stop = signal;
                break;
            }
        }
        assertNotNull(stop, "中间没有新的压缩丢失时，连续重读仍应累计到阈值停止");
        assertEquals("REPEATED_FILE_READ", stop.reason());
    }

    @Test
    void 压缩后原样重读同参数也不按连续重复停止() {
        LoopGuard guard = new LoopGuard(3, 4);
        String args = "{\"path\":\"/a.java\"}";
        guard.onToolCall("read_file", args);
        for (int round = 0; round < 3; round++) {
            guard.onCompactedReadPaths(Set.of("/a.java"));
            LoopGuard.Signal signal = guard.onToolCall("read_file", args);
            assertFalse(signal.isStop(), "压缩丢失后原样重读属于重新取证，不应按连续重复停止");
        }
    }

    @Test
    void 阈值为零时关闭检测() {
        LoopGuard guard = new LoopGuard(0, 0);

        for (int i = 0; i < 6; i++) {
            assertFalse(guard.onToolCall("read_file", "{}").isStop());
            assertFalse(guard.onFailure("read_file", "boom").isStop());
        }
        assertFalse(guard.onRoundEnd(false).isStop());
    }

    @Test
    void 阈值关闭时同一文件累计读取和搜索不拦截() {
        LoopGuard guard = new LoopGuard(0, 0);
        for (int i = 0; i < 10; i++) {
            LoopGuard.Signal r = guard.onToolCall("read_file", "{\"path\":\"/a.java\",\"offset\":" + i + "}");
            assertFalse(r.isStop(), "maxRepeats=0 时同文件累计读取不应拦截");
        }
        for (int i = 0; i < 25; i++) {
            LoopGuard.Signal s = guard.onToolCall("search_files",
                    "{\"pattern\":\"p" + i + "\",\"glob\":\"/a.java\"}");
            assertFalse(s.isStop(), "maxRepeats=0 时同文件累计搜索不应拦截");
        }
    }

    @Test
    void 全局搜索预算第十二次软提示且只提示一次() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 1; i <= 11; i++) {
            LoopGuard.Signal signal = guard.onToolCall("search_files", "{\"pattern\":\"p" + i + "\"}");
            assertEquals(LoopGuard.Kind.NONE, signal.kind(), "第 " + i + " 次搜索不应提示");
        }
        LoopGuard.Signal nudge = guard.onToolCall("find_references", "{\"symbol\":\"CommandService\"}");
        assertTrue(nudge.isNudge(), "find_references 也应计入全局搜索预算");
        assertEquals("SEARCH_BUDGET", nudge.reason());
        assertEquals(12, nudge.count());
        assertTrue(nudge.message().contains("累计搜索 12 次"));
        assertEquals(LoopGuard.Kind.NONE,
                guard.onToolCall("search_files", "{\"pattern\":\"p12\"}").kind(),
                "软提示只发一次");
    }

    @Test
    void 全局搜索预算第二十五次强提示且只提示一次() {
        LoopGuard guard = new LoopGuard(3, 4);
        LoopGuard.Signal signal = null;
        for (int i = 1; i <= 25; i++) {
            signal = guard.onToolCall("search_files", "{\"pattern\":\"p" + i + "\"}");
            if (i > 12 && i < 25) {
                assertEquals(LoopGuard.Kind.NONE, signal.kind(), "第 " + i + " 次不应重复提示");
            }
        }
        assertNotNull(signal);
        assertTrue(signal.isNudge());
        assertEquals("SEARCH_BUDGET", signal.reason());
        assertEquals(25, signal.count());
        assertTrue(signal.message().contains("【重要】"));
        assertEquals(LoopGuard.Kind.NONE,
                guard.onToolCall("search_files", "{\"pattern\":\"p26\"}").kind(),
                "强提示只发一次");
    }

    @Test
    void 搜索四十次且连续八轮无生产性动作时停止() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 0; i < 40; i++) {
            guard.onToolCall("search_files", "{\"pattern\":\"p" + i + "\"}");
        }
        for (int round = 0; round < 7; round++) {
            assertFalse(guard.onRoundEnd(true).isStop(),
                    "第 " + (round + 1) + " 轮未到 8 轮不应停止");
        }
        LoopGuard.Signal stop = guard.onRoundEnd(true);
        assertTrue(stop.isStop());
        assertEquals("SEARCH_BUDGET_EXCEEDED", stop.reason());
        assertEquals(40, stop.count());
    }

    @Test
    void 搜索四十次但有生产性动作时不停止() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 0; i < 40; i++) {
            guard.onToolCall("search_files", "{\"pattern\":\"p" + i + "\"}");
        }
        for (int round = 0; round < 12; round++) {
            guard.onProductiveAction();
            assertFalse(guard.onRoundEnd(true).isStop(),
                    "第 " + (round + 1) + " 轮有产出不应停止");
        }
    }

    @Test
    void 生产性动作会清零连续无产出轮数() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 0; i < 40; i++) {
            guard.onToolCall("search_files", "{\"pattern\":\"p" + i + "\"}");
        }
        for (int round = 0; round < 7; round++) {
            assertFalse(guard.onRoundEnd(true).isStop());
        }
        guard.onProductiveAction();
        assertFalse(guard.onRoundEnd(true).isStop(), "有产出的轮次清零计数");
        for (int round = 0; round < 7; round++) {
            assertFalse(guard.onRoundEnd(true).isStop(), "清零后重新累计 7 轮仍未到 8 轮");
        }
        LoopGuard.Signal stop = guard.onRoundEnd(true);
        assertTrue(stop.isStop());
        assertEquals("SEARCH_BUDGET_EXCEEDED", stop.reason());
    }

    @Test
    void 首次成功读取新文件算进展_纯阅读任务不会被误停() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 0; i < 40; i++) {
            guard.onToolCall("search_files", "{\"pattern\":\"p" + i + "\"}");
        }
        for (int round = 0; round < 7; round++) {
            assertFalse(guard.onRoundEnd(true).isStop());
        }
        guard.onReadFileSuccess("{\"path\":\"/new.java\"}");
        assertFalse(guard.onRoundEnd(true).isStop(), "首次读取新文件算进展，计数清零");
        for (int round = 0; round < 7; round++) {
            assertFalse(guard.onRoundEnd(true).isStop(), "清零后重新累计 7 轮仍未到 8 轮");
        }
        LoopGuard.Signal stop = guard.onRoundEnd(true);
        assertTrue(stop.isStop());
        assertEquals("SEARCH_BUDGET_EXCEEDED", stop.reason());
    }

    @Test
    void 重复读取已读文件不算进展() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 0; i < 40; i++) {
            guard.onToolCall("search_files", "{\"pattern\":\"p" + i + "\"}");
        }
        guard.onReadFileSuccess("{\"path\":\"/a.java\"}");
        assertFalse(guard.onRoundEnd(true).isStop());
        for (int round = 0; round < 7; round++) {
            guard.onReadFileSuccess("{\"path\":\"/a.java\"}");
            assertFalse(guard.onRoundEnd(true).isStop(), "重复读同一文件不应清零计数");
        }
        LoopGuard.Signal stop = guard.onRoundEnd(true);
        assertTrue(stop.isStop());
        assertEquals("SEARCH_BUDGET_EXCEEDED", stop.reason());
    }

    @Test
    void 非搜索工具不计入全局搜索预算() {
        LoopGuard guard = new LoopGuard(3, 4);
        for (int i = 0; i < 15; i++) {
            LoopGuard.Signal signal = guard.onToolCall("read_file", "{\"path\":\"/dir/f" + i + ".txt\"}");
            assertEquals(LoopGuard.Kind.NONE, signal.kind());
        }
    }
}
