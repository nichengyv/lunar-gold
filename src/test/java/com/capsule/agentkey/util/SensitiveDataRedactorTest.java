package com.capsule.agentkey.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SensitiveDataRedactorTest {

    @Test
    void Bearer与常见供应商token被脱敏() {
        String src = "Authorization: Bearer abcdef123456\nkey=sk-1234567890abcdef";
        String out = SensitiveDataRedactor.redact(src);

        assertFalse(out.contains("abcdef123456"));
        assertFalse(out.contains("sk-1234567890abcdef"));
        assertTrue(out.contains("Bearer ***"));
        assertTrue(out.contains("key=***"));
    }

    @Test
    void JSON与键值形式密码被脱敏() {
        String src = "{\"apiKey\":\"super-secret-value\",\"password\":\"p@ssw0rd\"}\n"
                + "DB_PASSWORD=mySecret123 TOKEN=abcdef1234";
        String out = SensitiveDataRedactor.redact(src);

        assertFalse(out.contains("super-secret-value"));
        assertFalse(out.contains("p@ssw0rd"));
        assertFalse(out.contains("mySecret123"));
        assertFalse(out.contains("abcdef1234"));
        assertTrue(out.contains("\"apiKey\":\"***\""));
        assertTrue(out.contains("DB_PASSWORD=***"));
    }

    @Test
    void 私有用户目录被部分脱敏() {
        String src = "C:\\Users\\alice\\project\\a.txt 和 /home/bob/.ssh/id_rsa";
        String out = SensitiveDataRedactor.redact(src);

        assertFalse(out.contains("alice"));
        assertFalse(out.contains("bob"));
        assertTrue(out.contains("C:\\Users\\***\\project\\a.txt"));
        assertTrue(out.contains("/home/***/.ssh/id_rsa"));
    }

    @Test
    void 仅凭据脱敏时保留命令输出里的工作区路径() {
        String src = "DB_PASSWORD=mySecret123\nC:\\Users\\alice\\project\\src\\Main.java";
        String out = SensitiveDataRedactor.redactSecrets(src);

        assertFalse(out.contains("mySecret123"));
        assertTrue(out.contains("DB_PASSWORD=***"));
        assertTrue(out.contains("C:\\Users\\alice\\project\\src\\Main.java"),
                "命令输出里的路径必须保留，否则编译/报错定位会失效");
    }

    @Test
    void 普通命令输出保持不变且脱敏幂等() {
        String normal = "Tests run: 12, Failures: 0, Errors: 0\nBUILD SUCCESS";
        assertEquals(normal, SensitiveDataRedactor.redact(normal));

        String once = SensitiveDataRedactor.redact("Authorization: Bearer abcdef123456 token=mySecret");
        assertEquals(once, SensitiveDataRedactor.redact(once));
    }
}
