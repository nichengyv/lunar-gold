package com.capsule.agentkey.service;

import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.exception.ErrorCode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * shell 模式下的命令三级策略（P1-1 / B5d）：ALLOW（允许列表放行）、ASK（未命中允许列表，
 * 进入审批链路由用户确认）、DENY（硬拒绝，永不执行）。
 *
 * <p>纯函数、不依赖 Spring：执行前的预检（{@code CommandService.validate}）与真正的
 * 执行共用同一份判定，避免「预检说可以、执行又拒绝」。</p>
 *
 * <p>规则语法刻意保持简单：</p>
 * <ul>
 *   <li>末尾 {@code *} 表示前缀匹配，按空白边界对齐：{@code npm *} 匹配 {@code npm test}，
 *       不匹配 {@code npminstall}；</li>
 *   <li>没有 {@code *} 表示整条命令精确匹配；</li>
 *   <li>所有匹配大小写不敏感，连续空白归一化为一个空格；</li>
 *   <li>拒绝规则是字面子串（best-effort），始终先于允许规则判定。</li>
 * </ul>
 *
 * <p>拒绝列表只能降低风险，不能作为安全边界；真正的边界是审批与后续沙箱。</p>
 */
public final class ShellCommandPolicy {

    /** shell 命令字符串上限：比 restricted 模式（1000）放宽，但仍避免异常输入 */
    public static final int MAX_COMMAND_LENGTH = 4000;

    /** 默认允许列表：沿用 restricted 模式的程序白名单，映射为前缀规则 */
    static final List<String> DEFAULT_ALLOW = List.of(
            "npm *", "npx *", "node *", "pnpm *", "yarn *",
            "git *", "mvn *", "mvnw *", "java *", "javac *",
            "gradle *", "gradlew *", "python *", "python3 *",
            "pip *", "pip3 *", "pytest *", "go *", "dotnet *",
            "cargo *", "make *", "cmake *", "tsc *", "vite *");

    /**
     * 内置拒绝列表：字面子串，大小写不敏感。
     * 不包含 {@code *}——这里是子串而不是通配符，写成 {@code "| sh"} 才能命中任意管道。
     */
    static final List<String> BUILTIN_DENY = List.of(
            "rm -rf /", "rm -rf ~", "rm -rf $home", "del /s /q", "format ",
            "shutdown", "reboot", "mkfs", "dd if=", "reg delete", "reg add",
            "git push --force", "git push -f", "git reset --hard", "git clean -",
            "git checkout -f", "chmod 777 /",
            "| sh", "|sh", "| bash", "|bash", "iex(", "-encodedcommand");

    private ShellCommandPolicy() {
    }

    /** 默认允许列表（供设置页展示「留空时生效」的规则） */
    public static List<String> defaultAllow() {
        return DEFAULT_ALLOW;
    }

    /** 内置拒绝列表（只读展示；用户不可删除） */
    public static List<String> builtinDeny() {
        return BUILTIN_DENY;
    }

    /** 三级判定：ALLOW 命中允许列表；ASK 未命中允许列表但允许进入审批；DENY 硬拒绝 */
    public enum Verdict { ALLOW, ASK, DENY }

    /**
     * 判定结果。
     *
     * @param verdict ALLOW / ASK / DENY
     * @param rule    命中的规则（允许规则或拒绝规则），未命中时为 null
     * @param reason  拒绝原因；非 DENY 时为 null
     */
    public record Decision(Verdict verdict, String rule, String reason) {

        /** 是否允许进入后续链路（审批或执行）；ASK 与 ALLOW 都通过策略预检，只有 DENY 被拦下 */
        public boolean allowed() {
            return verdict != Verdict.DENY;
        }

        static Decision allow(String rule) {
            return new Decision(Verdict.ALLOW, rule, null);
        }

        static Decision ask() {
            return new Decision(Verdict.ASK, null, null);
        }

        static Decision deny(String rule, String reason) {
            return new Decision(Verdict.DENY, rule, reason);
        }
    }

    /** 解析后的规则集：allow 已经回落过默认值，deny 只含用户追加项 */
    public record Rules(List<String> allow, List<String> deny) {

        public static Rules defaults() {
            return new Rules(DEFAULT_ALLOW, List.of());
        }
    }

    /**
     * 解析用户配置。允许列表为空时回落到 {@link #DEFAULT_ALLOW}；
     * 非空时整体替换默认值，便于用户收紧范围。
     *
     * @throws BusinessException 规则非法（空规则、星号不在末尾、裸星号）
     */
    public static Rules parse(String allowRaw, String denyRaw) {
        List<String> allow = splitRules(allowRaw);
        if (allow.isEmpty()) {
            allow = DEFAULT_ALLOW;
        } else {
            allow.forEach(ShellCommandPolicy::validateAllowRule);
        }
        List<String> deny = splitRules(denyRaw);
        deny.forEach(ShellCommandPolicy::validateDenyRule);
        return new Rules(List.copyOf(allow), List.copyOf(deny));
    }

    /** 允许规则：末尾可选 {@code *}，其他位置出现星号视为非法 */
    private static void validateAllowRule(String rule) {
        String normalized = normalize(rule);
        if (normalized.isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "允许规则不能为空");
        }
        int star = normalized.indexOf('*');
        if (star >= 0 && star != normalized.length() - 1) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "允许规则中的 * 只能出现在末尾：" + rule);
        }
        if ("*".equals(normalized)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "允许规则不能只有 *，请写明程序名或前缀，如 \"python *\"");
        }
    }

    /** 拒绝规则：字面子串，不接受空串；星号按普通字符处理，避免用户误以为支持通配 */
    private static void validateDenyRule(String rule) {
        if (normalize(rule).isEmpty()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "拒绝规则不能为空");
        }
    }

    /** 换行或逗号分隔；忽略空行与 # 注释行 */
    private static List<String> splitRules(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<String> rules = new ArrayList<>();
        for (String line : raw.split("[,\\r\\n]")) {
            String rule = line.trim();
            if (rule.isEmpty() || rule.startsWith("#")) {
                continue;
            }
            rules.add(rule);
        }
        return rules;
    }

    /**
     * 判定一条命令。
     * 顺序：空/超长 → 内置拒绝 → 用户拒绝 → 允许列表 → ASK（未命中允许列表，进入审批）。
     */
    public static Decision check(String command, Rules rules) {
        return check(command, rules, false);
    }

    /**
     * @param allowAny 沙箱隔离生效时为 true：跳过允许列表（内置/用户拒绝列表仍然生效），
     *                 对应「沙箱内放开、沙箱外收紧」原则
     */
    public static Decision check(String command, Rules rules, boolean allowAny) {
        if (command == null || command.isBlank()) {
            return Decision.deny(null, "命令不能为空");
        }
        String normalized = normalize(command);
        if (normalized.length() > MAX_COMMAND_LENGTH) {
            return Decision.deny(null,
                    "命令过长（上限 " + MAX_COMMAND_LENGTH + " 字符），请拆分为多条更小的命令");
        }
        for (String deny : BUILTIN_DENY) {
            if (normalized.contains(deny)) {
                return Decision.deny(deny, "命令命中内置拒绝规则：" + deny);
            }
        }
        for (String deny : rules.deny()) {
            String d = normalize(deny);
            if (!d.isEmpty() && normalized.contains(d)) {
                return Decision.deny(deny, "命令命中拒绝规则：" + deny);
            }
        }
        if (allowAny) {
            return Decision.allow("sandbox");
        }
        for (String rule : rules.allow()) {
            if (matches(rule, normalized) || matches(rule, withExecutableBasename(normalized))) {
                return Decision.allow(rule);
            }
        }
        return Decision.ask();
    }

    /**
     * 若命令首段是带路径的可执行文件（如 {@code D:\python3.11.2\python.exe -c ...}），
     * 把路径剥掉、只保留可执行文件名（再去掉 {@code .exe/.cmd/.bat/.com}），
     * 让它能命中 {@code python *} 这类按程序名写的允许规则。
     * 首段不含路径分隔符时原样返回。
     */
    private static String withExecutableBasename(String command) {
        int space = command.indexOf(' ');
        String exe = space < 0 ? command : command.substring(0, space);
        if (!exe.contains("\\") && !exe.contains("/")) {
            return command;
        }
        int lastSlash = Math.max(exe.lastIndexOf('\\'), exe.lastIndexOf('/'));
        String basename = exe.substring(lastSlash + 1);
        for (String ext : new String[]{".exe", ".cmd", ".bat", ".com"}) {
            if (basename.endsWith(ext)) {
                basename = basename.substring(0, basename.length() - ext.length());
                break;
            }
        }
        String rest = space < 0 ? "" : command.substring(space);
        return basename + rest;
    }

    /**
     * 规则匹配。传入的 command 应已 normalize；规则内部会再次 normalize，
     * 便于单测直接调用。
     */
    public static boolean matches(String rule, String command) {
        String r = normalize(rule);
        String c = normalize(command);
        if (r.isEmpty()) {
            return false;
        }
        if (r.endsWith("*")) {
            String prefix = r.substring(0, r.length() - 1).trim();
            if (prefix.isEmpty()) {
                return false;
            }
            // 按空白边界对齐：npm * 匹配 "npm test"，不匹配 "npminstall"
            return c.equals(prefix) || c.startsWith(prefix + " ");
        }
        return c.equals(r);
    }

    /** 小写 + 去首尾空白 + 连续空白归一化 */
    static String normalize(String text) {
        if (text == null) {
            return "";
        }
        return text.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }
}
