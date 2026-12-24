package com.capsule.agentkey.verify;

import java.util.List;

/**
 * P5-06：一次项目验证的汇总结果。
 *
 * <p>状态必须区分「未配置」「环境不可用」「命令失败」和「通过」：只有 {@link Status#PASSED}
 * 才能作为完成证据；其余状态都要在用户界面与模型上下文里如实呈现。
 *
 * @param status            验证状态
 * @param configPath        验证配置相对路径
 * @param configured        是否成功加载到有效命令列表
 * @param attempt           本次是当前 run 的第几次验证（从 1 开始）
 * @param maxAttempts       本次 run 允许的最大验证次数
 * @param commands           各命令执行结果
 * @param failureFingerprint 失败指纹；非失败状态为空串
 * @param message           面向用户的简短结论
 */
public record VerifyResult(Status status, String configPath, boolean configured,
                           int attempt, int maxAttempts, List<CommandOutcome> commands,
                           String failureFingerprint, String message) {

    public enum Status { PASSED, FAILED, NOT_CONFIGURED, UNAVAILABLE }

    public record CommandOutcome(String name, String command, String cwd, boolean required,
                                 int exitCode, boolean timedOut, long durationMs,
                                 boolean skipped, String outputTail,
                                 boolean truncated, String issue) {

        /** 兼容既有构造：M2 新增 truncated / issue 字段默认 false / 空串 */
        public CommandOutcome(String name, String command, String cwd, boolean required,
                              int exitCode, boolean timedOut, long durationMs,
                              boolean skipped, String outputTail) {
            this(name, command, cwd, required, exitCode, timedOut, durationMs, skipped,
                    outputTail, false, "");
        }

        /**
         * 命令是否失败。M2 起除了 non-zero / 超时，输出 0 测试保护等 issue 也视为失败，
         * 即使进程退出码为 0，避免把「没跑任何测试」误报为验证通过。
         */
        public boolean failed() {
            return !skipped && (timedOut || exitCode != 0 || (issue != null && !issue.isBlank()));
        }
    }

    public VerifyResult {
        status = status == null ? Status.NOT_CONFIGURED : status;
        configPath = configPath == null ? "" : configPath;
        commands = commands == null ? List.of() : List.copyOf(commands);
        failureFingerprint = failureFingerprint == null ? "" : failureFingerprint;
        message = message == null ? "" : message;
    }

    public boolean passed() {
        return status == Status.PASSED;
    }

    public boolean failed() {
        return status == Status.FAILED;
    }

    /** 供下一轮模型上下文使用的紧凑文本；明确禁止把未验证说成通过 */
    public String formatForPrompt() {
        StringBuilder sb = new StringBuilder("【验证结果】\n");
        switch (status) {
            case PASSED -> sb.append("验证命令全部通过（第 ").append(attempt).append('/')
                    .append(maxAttempts).append(" 次）。不要重复执行验证，直接总结结果。");
            case FAILED -> {
                sb.append("验证失败（第 ").append(attempt).append('/').append(maxAttempts)
                        .append(" 次）。\n");
                boolean anyZeroTests = false;
                boolean anyTimedOut = false;
                boolean anyTruncated = false;
                for (CommandOutcome command : commands) {
                    if (!command.failed()) {
                        continue;
                    }
                    sb.append("- ").append(command.name().isBlank() ? command.command() : command.name())
                            .append(command.required() ? "（必跑）" : "（可选）")
                            .append(" exit=").append(command.exitCode())
                            .append(command.timedOut() ? " 超时" : "")
                            .append(command.truncated() ? " 输出已截断" : "")
                            .append(" 耗时=").append(command.durationMs()).append("ms\n");
                    if (command.issue() != null && !command.issue().isBlank()) {
                        anyZeroTests = anyZeroTests || command.issue().contains("0 tests")
                                || command.issue().contains("0 个测试");
                        sb.append("问题：").append(command.issue()).append('\n');
                    }
                    anyTimedOut = anyTimedOut || command.timedOut();
                    anyTruncated = anyTruncated || command.truncated();
                    if (command.outputTail() != null && !command.outputTail().isBlank()) {
                        sb.append(command.outputTail()).append('\n');
                    }
                }
                if (anyZeroTests) {
                    sb.append("提示：测试命令没有执行任何用例（0 tests）时不算验证通过，请补充或修正测试，"
                            + "或在 ").append(configPath).append(" 中显式配置有效的验证命令。\n");
                }
                if (anyTimedOut) {
                    sb.append("提示：验证命令超时；请检查是否等待交互输入或启动常驻进程，"
                            + "缩小验证范围，或在 ").append(configPath).append(" 中调大 timeoutSeconds。\n");
                }
                if (anyTruncated) {
                    sb.append("提示：验证输出过长已被截断（仅保留尾部）；请优先查看尾部报错，"
                            + "或缩小单次验证范围（例如只跑相关测试）。\n");
                }
                sb.append("请修复上述失败后再次修改文件；验证通过前不要声称任务已完成。");
            }
            case NOT_CONFIGURED -> sb.append("项目未配置验证命令（").append(configPath)
                    .append("）。不要声称验证已通过；如条件允许，请向用户说明需要配置验证或人工审查变更。");
            case UNAVAILABLE -> sb.append("验证无法执行：").append(message)
                    .append("。不要声称验证已通过；请修复环境或改用可用的验证方式。\n")
                    .append("处理建议：1) 按上述提示安装缺失工具、修正执行目录或运行环境；"
                            + "2) 可在 ").append(configPath).append(" 显式覆盖验证命令（优先级最高）；"
                            + "3) 若命令超时，检查是否等待交互输入或调大 timeoutSeconds。");
        }
        return sb.toString();
    }
}
