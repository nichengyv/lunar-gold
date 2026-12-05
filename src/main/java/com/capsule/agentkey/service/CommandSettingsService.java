package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.UserSetting;
import com.capsule.agentkey.repository.UserSettingRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 命令执行设置：允许 / 拒绝列表的读写与生效规则（docs/COMMAND_SHELL_MODE_PLAN.md P1-4）。
 *
 * <p>只有列表是用户可配置的；执行模式由服务端配置决定，不暴露给设置页。</p>
 */
@Service
@Slf4j
public class CommandSettingsService {

    private final UserSettingRepository settingRepo;
    private final String mode;
    private final String shellType;

    public CommandSettingsService(
            UserSettingRepository settingRepo,
            @Value("${workspace.command.mode:restricted}") String mode,
            @Value("${workspace.command.shell-type:cmd}") String shellType) {
        this.settingRepo = settingRepo;
        this.mode = mode;
        this.shellType = shellType;
    }

    /**
     * 设置页展示状态。
     *
     * @param shellMode    当前是否 shell 执行（前端据此决定是否展示本区块的说明）
     * @param allow        用户配置的允许规则原文（空表示使用内置默认）
     * @param deny         用户追加的拒绝规则原文
     * @param defaultAllow 内置默认允许规则（只读）
     * @param builtinDeny  内置拒绝规则（只读，不可删除）
     */
    public record State(String mode, String shellType, boolean shellMode,
                        String allow, String deny,
                        List<String> defaultAllow, List<String> builtinDeny) {
    }

    public State state(Long userId) {
        UserSetting setting = userId == null ? null : settingRepo.findByUserId(userId).orElse(null);
        String allow = setting == null ? "" : nullToEmpty(setting.getCommandAllow());
        String deny = setting == null ? "" : nullToEmpty(setting.getCommandDeny());
        return new State(mode, shellType, shellMode(),
                allow, deny, ShellCommandPolicy.defaultAllow(), ShellCommandPolicy.builtinDeny());
    }

    /** 保存前先解析校验：非法规则直接报错，避免存进去后每轮命令都失败 */
    @Transactional
    public State save(Long userId, String allow, String deny) {
        ShellCommandPolicy.parse(allow, deny);
        UserSetting setting = settingRepo.findByUserId(userId).orElseGet(() -> {
            UserSetting created = new UserSetting();
            created.setUserId(userId);
            return created;
        });
        setting.setCommandAllow(trimToNull(allow));
        setting.setCommandDeny(trimToNull(deny));
        settingRepo.save(setting);
        log.info("命令执行规则已更新 [userId={}, allowLines={}, denyLines={}]",
                userId, lineCount(allow), lineCount(deny));
        return state(userId);
    }

    /** 执行侧取规则：用户设置优先；没有记录时回落内置默认 */
    public ShellCommandPolicy.Rules rulesFor(Long userId) {
        if (userId == null) {
            return ShellCommandPolicy.parse("", "");
        }
        UserSetting setting = settingRepo.findByUserId(userId).orElse(null);
        if (setting == null) {
            return ShellCommandPolicy.parse("", "");
        }
        return ShellCommandPolicy.parse(setting.getCommandAllow(), setting.getCommandDeny());
    }

    private boolean shellMode() {
        return "shell".equalsIgnoreCase(mode == null ? "" : mode.trim());
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** 空串存 NULL，便于区分「没配过」与「配了空」 */
    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    private static long lineCount(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        return value.lines().filter(line -> !line.isBlank() && !line.trim().startsWith("#")).count();
    }
}
