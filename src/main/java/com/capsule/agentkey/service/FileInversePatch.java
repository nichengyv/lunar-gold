package com.capsule.agentkey.service;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * M3 第三阶段：大文件编辑的逆补丁。
 *
 * <p>不保存整文件前后内容，只记录每次替换发生的位置与还原文本。每个步骤记录
 * 输入/输出 SHA-256：撤回时先校验当前文件 hash 与最新步骤输出一致，应用逆操作后再核对
 * 输入 hash，任一步不符即视为外部改动并拒绝覆盖。</p>
 *
 * <p>step.operations 的 offset/deleteLength 均以该步骤「输出文件」的字符坐标为基准，
 * 指向写入的新文本；撤回时在该位置删除 deleteLength 个字符并写回 replacement。</p>
 */
public record FileInversePatch(int version, List<Step> steps) {

    public static final int CURRENT_VERSION = 1;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public FileInversePatch {
        steps = steps == null ? List.of() : List.copyOf(steps);
    }

    public record Step(String inputHash, String outputHash, List<Operation> operations) {
        public Step {
            operations = operations == null ? List.of() : List.copyOf(operations);
        }
    }

    public record Operation(long offset, int deleteLength, String replacement) {
        public Operation {
            replacement = replacement == null ? "" : replacement;
        }
    }

    public static FileInversePatch ofSteps(List<Step> forwardSteps) {
        return new FileInversePatch(CURRENT_VERSION, forwardSteps == null ? List.of() : forwardSteps);
    }

    /** 撤回顺序：编辑步骤正序记录，逆序回滚 */
    public List<Step> revertSteps() {
        List<Step> reversed = new ArrayList<>(steps);
        Collections.reverse(reversed);
        return reversed;
    }

    public String toJson() {
        try {
            return MAPPER.writeValueAsString(this);
        } catch (Exception e) {
            throw new IllegalStateException("序列化逆补丁失败：" + e.getMessage(), e);
        }
    }

    public static FileInversePatch parse(String json) {
        if (json == null || json.isBlank()) {
            return new FileInversePatch(CURRENT_VERSION, List.of());
        }
        try {
            FileInversePatch patch = MAPPER.readValue(json, FileInversePatch.class);
            return patch == null ? new FileInversePatch(CURRENT_VERSION, List.of())
                    : new FileInversePatch(patch.version(), patch.steps());
        } catch (Exception e) {
            throw new IllegalArgumentException("解析逆补丁失败：" + e.getMessage(), e);
        }
    }
}
