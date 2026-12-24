package com.capsule.agentkey.util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * P1-3：命令风险分类（纯函数、确定性，不调用模型）。
 *
 * <p>自动审批档位下不是「所有命令都要问」，而是只拦真正可能造成不可逆损失或越权的命令：
 * 递归删除、格式化/系统控制、破坏性 Git、数据库清空、权限修改、下载即执行、外传本地文件、
 * PowerShell 编码命令等。普通构建/测试/查看命令继续放行。</p>
 *
 * <p>本类只负责审批层的风险判断与说明，硬性白名单/沙箱仍在 CommandService 与 ShellCommandPolicy。</p>
 */
public final class CommandRisk {

    /** 风险分类结果；summary 只用于审批卡片提示，不替代完整命令展示 */
    public record Assessment(boolean destructive, String category, String reason, String summary) {
        public static Assessment safe(String command) {
            return new Assessment(false, "NORMAL", null, summarize(command));
        }
    }

    private static final int SUMMARY_MAX_CHARS = 180;

    private static final Pattern ENV_ASSIGNMENT = Pattern.compile(
            "^(?:[a-zA-Z_][a-zA-Z0-9_]*=\\S+\\s+)+");
    private static final Pattern CMD_WRAPPER = Pattern.compile("^(?:cmd(?:\\.exe)?)\\s+/c\\s+(.*)$",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern POWERSHELL_WRAPPER = Pattern.compile(
            "^(?:powershell(?:\\.exe)?|pwsh(?:\\.exe)?)\\b(.*)$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern SHELL_C_WRAPPER = Pattern.compile(
            "^(?:sh|bash|zsh|dash|fish)\\s+-c\\s+[\"']?(.*?)[\"']?$", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern RECURSIVE_RM = Pattern.compile(
            "\\brm\\s+[^;&|]*(?:-[a-z]*r[a-z]*|--recursive)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern FIND_DELETE = Pattern.compile(
            "\\bfind\\b[^;&|]*\\s-(?:delete|exec\\s+rm)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEL_RECURSIVE = Pattern.compile(
            "\\b(?:del|erase)\\b[^;&|]*\\s[/-][sq](?:\\s|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern RD_RECURSIVE = Pattern.compile(
            "\\b(?:rd|rmdir)\\b[^;&|]*\\s[/-][sq](?:\\s|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern POWERSHELL_REMOVE_RECURSIVE = Pattern.compile(
            "\\bremove-item\\b[^;&|]*\\s-(?:recurse|r)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern XARGS_RM = Pattern.compile(
            "\\bxargs\\b[^;&|]*\\brm\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern GIT_PUSH_FORCE = Pattern.compile(
            "\\bgit\\b[^;&|]*\\bpush\\b[^;&|]*(?:\\s--force(?:-with-lease)?\\b|\\s-f\\b|\\s\\+\\S+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern GIT_RESET_HARD = Pattern.compile(
            "\\bgit\\b[^;&|]*\\breset\\b[^;&|]*--hard\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern GIT_CLEAN = Pattern.compile(
            "\\bgit\\b[^;&|]*\\bclean\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern GIT_CHECKOUT_FORCE = Pattern.compile(
            "\\bgit\\b[^;&|]*\\bcheckout\\b[^;&|]*\\s-f\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DATABASE_DESTRUCTIVE = Pattern.compile(
            "\\b(?:drop\\s+database|drop\\s+table|truncate\\s+table)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ROOT_PERMISSION_CHANGE = Pattern.compile(
            "\\b(?:chmod\\s+(?:-r\\s+)?777\\s+/|chown\\s+-r\\s+\\S+\\s+/|chgrp\\s+-r\\s+\\S+\\s+/)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PIPE_TO_SHELL = Pattern.compile(
            "\\b(?:curl|wget)\\b[^\\n]*\\|\\s*(?:sh|bash|zsh|dash|fish|powershell|pwsh|cmd|iex)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DOWNLOAD_EXECUTE = Pattern.compile(
            "(?:invoke-expression|iex)\\s*\\(?[^\\n]*(?:downloadstring|wget|curl|iwr)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NETWORK_EXFIL = Pattern.compile(
            "\\b(?:curl|wget)\\b[^;&|]*(?:--data(?:-binary|-raw)?\\s+@|\\s-d\\s+@|\\s-f\\s+[^;&|]*=@|\\s-t\\s+\\S+)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern POWERSHELL_ENCODED = Pattern.compile(
            "\\s-(?:enc|encodedcommand|e)\\s+\\S+", Pattern.CASE_INSENSITIVE);
    private static final Pattern SYSTEM_CONTROL = Pattern.compile(
            "^(?:format\\s+|mkfs(?:\\.\\w+)?\\b|diskpart\\b|shutdown\\b|reboot\\b|poweroff\\b|halt\\b)",
            Pattern.CASE_INSENSITIVE);

    private CommandRisk() {
    }

    public static boolean isDestructive(String command) {
        return analyze(command).destructive();
    }

    /**
     * 分析命令是否属于必须人工确认的高风险操作。
     *
     * @param command 完整命令行（shell 模式下可能含串联/管道）
     * @return 风险评估；safe 时 destructive=false、reason=null
     */
    public static Assessment analyze(String command) {
        String summary = summarize(command);
        if (command == null || command.isBlank()) {
            return Assessment.safe(command);
        }
        String normalized = command.trim();
        // 管道会在 splitSegments 中被拆开，下载执行必须在拆分前整体判断
        if (PIPE_TO_SHELL.matcher(normalized).find()) {
            return new Assessment(true, "NETWORK_EXECUTE", "下载并直接执行远程脚本", summary);
        }
        for (String segment : splitSegments(normalized)) {
            Assessment assessment = analyzeSegment(segment, summary);
            if (assessment.destructive()) {
                return assessment;
            }
        }
        return Assessment.safe(normalized);
    }

    private static Assessment analyzeSegment(String rawSegment, String summary) {
        String segment = rawSegment == null ? "" : rawSegment.trim();
        if (segment.isEmpty()) {
            return Assessment.safe(segment);
        }
        String c = segment.toLowerCase(Locale.ROOT);

        // 去掉前置环境变量赋值与 sudo，避免 `FOO=1 sudo rm -rf` 绕过
        boolean stripped;
        do {
            stripped = false;
            String withoutEnv = ENV_ASSIGNMENT.matcher(c).replaceFirst("");
            if (!withoutEnv.equals(c)) {
                c = withoutEnv;
                stripped = true;
            }
            if (c.startsWith("sudo ") || c.startsWith("doas ")) {
                c = c.substring(c.indexOf(' ') + 1).trim();
                stripped = true;
            }
        } while (stripped && !c.isEmpty());

        // Windows cmd /c 包装：递归分析内部命令
        var cmdMatcher = CMD_WRAPPER.matcher(c);
        if (cmdMatcher.matches()) {
            return analyzeSegment(stripOuterQuotes(cmdMatcher.group(1)), summary);
        }
        // 解释器 -c 包装：分析引号内脚本
        var shellMatcher = SHELL_C_WRAPPER.matcher(c);
        if (shellMatcher.matches()) {
            return analyzeSegment(stripOuterQuotes(shellMatcher.group(1)), summary);
        }
        // PowerShell 包装：编码命令是高风险；普通 -Command 分析内部命令
        var psMatcher = POWERSHELL_WRAPPER.matcher(c);
        if (psMatcher.matches()) {
            String rest = psMatcher.group(1);
            if (POWERSHELL_ENCODED.matcher(rest).find()) {
                return new Assessment(true, "HIDDEN_POWERSHELL", "隐藏/编码 PowerShell 命令", summary);
            }
            if (POWERSHELL_REMOVE_RECURSIVE.matcher(rest).find()) {
                return new Assessment(true, "RECURSIVE_DELETE", "递归删除目录", summary);
            }
            String inner = rest.replaceFirst("^\\s*-(?:command|c)\\s+", "").trim();
            if (!inner.isEmpty()) {
                return analyzeSegment(stripOuterQuotes(inner), summary);
            }
        }

        if (SYSTEM_CONTROL.matcher(c).find()) {
            return new Assessment(true, "SYSTEM_CONTROL", "磁盘格式化或系统关机/重启操作", summary);
        }
        if (RECURSIVE_RM.matcher(c).find() || FIND_DELETE.matcher(c).find() || XARGS_RM.matcher(c).find()
                || DEL_RECURSIVE.matcher(c).find() || RD_RECURSIVE.matcher(c).find()
                || POWERSHELL_REMOVE_RECURSIVE.matcher(c).find()) {
            return new Assessment(true, "RECURSIVE_DELETE", "递归删除目录或批量删除文件", summary);
        }
        if (GIT_PUSH_FORCE.matcher(c).find() || GIT_RESET_HARD.matcher(c).find()
                || GIT_CLEAN.matcher(c).find() || GIT_CHECKOUT_FORCE.matcher(c).find()) {
            return new Assessment(true, "GIT_DESTRUCTIVE", "破坏性 Git 操作（强推/硬重置/清理/强制切换）", summary);
        }
        if (DATABASE_DESTRUCTIVE.matcher(c).find()) {
            return new Assessment(true, "DATABASE_DROP", "删除或清空数据库表", summary);
        }
        if (ROOT_PERMISSION_CHANGE.matcher(c).find()) {
            return new Assessment(true, "PERMISSION_CHANGE", "修改根目录权限", summary);
        }
        if (PIPE_TO_SHELL.matcher(c).find() || DOWNLOAD_EXECUTE.matcher(c).find()) {
            return new Assessment(true, "NETWORK_EXECUTE", "下载并直接执行远程脚本", summary);
        }
        if (NETWORK_EXFIL.matcher(c).find()) {
            return new Assessment(true, "NETWORK_EXFIL", "通过网络上传/外传本地文件", summary);
        }
        return Assessment.safe(segment);
    }

    /** 按顶层 && || ; | 换行 拆分命令，忽略单双引号内的分隔符 */
    static List<String> splitSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char ch = command.charAt(i);
            if (quote != 0) {
                current.append(ch);
                if (ch == quote) {
                    quote = 0;
                }
                continue;
            }
            if (ch == '\'' || ch == '"') {
                quote = ch;
                current.append(ch);
                continue;
            }
            boolean split = ch == ';' || ch == '\n' || ch == '\r';
            if (ch == '&' || ch == '|') {
                // 单个或双个分隔符都切开；当前字符本身不进入片段
                if (i + 1 < command.length() && command.charAt(i + 1) == ch) {
                    i++;
                }
                split = true;
            }
            if (split) {
                addSegment(segments, current);
                current.setLength(0);
            } else {
                current.append(ch);
            }
        }
        addSegment(segments, current);
        return segments;
    }

    private static void addSegment(List<String> segments, StringBuilder current) {
        String s = current.toString().trim();
        if (!s.isEmpty()) {
            segments.add(s);
        }
    }

    private static String stripOuterQuotes(String value) {
        String s = value == null ? "" : value.trim();
        if (s.length() >= 2 && ((s.startsWith("'") && s.endsWith("'"))
                || (s.startsWith("\"") && s.endsWith("\"")))) {
            return s.substring(1, s.length() - 1).trim();
        }
        return s;
    }

    private static String summarize(String command) {
        if (command == null) {
            return "";
        }
        String s = command.trim().replaceAll("\\s+", " ");
        return s.length() > SUMMARY_MAX_CHARS ? s.substring(0, SUMMARY_MAX_CHARS) + "…" : s;
    }
}
