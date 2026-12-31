package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.UserSetting;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.repository.UserSettingRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** P1-4：命令执行设置（允许/拒绝列表）读写与生效 */
class CommandSettingsServiceTest {

    private UserSettingRepository repo;
    private CommandSettingsService svc;
    private UserSetting stored;

    @BeforeEach
    void setup() {
        repo = mock(UserSettingRepository.class);
        svc = new CommandSettingsService(repo, "shell", "cmd");
        stored = new UserSetting();
        stored.setUserId(1L);
        when(repo.findByUserId(1L)).thenAnswer(invocation -> Optional.of(stored));
        when(repo.save(any(UserSetting.class))).thenAnswer(invocation -> invocation.getArgument(0));
    }

    @Test
    void 未配置时展示内置默认列表() {
        CommandSettingsService.State state = svc.state(1L);
        assertTrue(state.shellMode());
        assertEquals("", state.allow());
        assertFalse(state.defaultAllow().isEmpty());
        assertTrue(state.builtinDeny().contains("git push --force"), state.builtinDeny().toString());
    }

    @Test
    void 保存后规则立即生效() {
        svc.save(1L, "npm *\ngit status", "npm publish");
        ShellCommandPolicy.Rules rules = svc.rulesFor(1L);
        assertTrue(ShellCommandPolicy.check("npm test", rules).allowed());
        assertTrue(ShellCommandPolicy.check("git status", rules).allowed());
        assertEquals(ShellCommandPolicy.Verdict.ASK,
                ShellCommandPolicy.check("git status -s", rules).verdict());
        assertEquals(ShellCommandPolicy.Verdict.DENY,
                ShellCommandPolicy.check("npm publish --tag next", rules).verdict());
        assertFalse(ShellCommandPolicy.check("npm publish --tag next", rules).allowed());
    }

    @Test
    void 清空允许列表回落默认() {
        svc.save(1L, "", "");
        assertTrue(ShellCommandPolicy.check("npm test", svc.rulesFor(1L)).allowed());
    }

    @Test
    void 非法规则不写库() {
        assertThrows(BusinessException.class, () -> svc.save(1L, "npm * test", ""));
        verify(repo, never()).save(any(UserSetting.class));
    }

    @Test
    void restricted模式下shellMode为false() {
        CommandSettingsService restricted = new CommandSettingsService(repo, "restricted", "cmd");
        assertFalse(restricted.state(1L).shellMode());
    }
}
