package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.CommandService;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.sandbox.SandboxSettings;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 环境探测工具：一次调用回答「有没有装 / 什么版本 / 命令为什么找不到 / 沙箱为什么不生效」。
 *
 * <p>存在的理由：没有它时模型只能用 run_command 试探（`where mvn`、`mvn -version`），
 * 既会被命令白名单挡住（where 不在白名单），又可能触发审批，还可能因为沙箱降级而误判环境。
 * 这里只读：定位可执行文件 + 跑一次版本查询，不写工作区、不改环境。
 */
@Component
public class ProbeToolchainTool implements BaseTool {

    /** 默认探测的常见开发工具，按依赖顺序排列 */
    private static final List<String> DEFAULT_PROGRAMS = List.of(
            "java", "javac", "mvn", "gradle", "node", "npm", "pnpm", "yarn", "python", "git");

    /** 版本参数：java/mvn 不吃 --version */
    private static final Map<String, String> VERSION_FLAGS = Map.of(
            "java", "-version",
            "javac", "-version",
            "mvn", "-v");

    private static final int VERSION_TIMEOUT_SECONDS = 4;

    private final ProjectService projectService;
    private final CommandService commandService;
    private final com.capsule.agentkey.service.sandbox.SandboxSettings sandboxSettings;

    public ProbeToolchainTool(ProjectService projectService, CommandService commandService,
                              com.capsule.agentkey.service.sandbox.SandboxSettings sandboxSettings) {
        this.projectService = projectService;
        this.commandService = commandService;
        this.sandboxSettings = sandboxSettings;
    }

    @Override
    public String getName() {
        return "probe_toolchain";
    }

    /** 只读：不写工作区、不改环境，可与其它连续只读调用并发 */
    @Override
    public boolean readOnly() {
        return true;
    }

    @Override
    public Capability requiredCapability() {
        return Capability.LOCAL_WORKSPACE;
    }

    @Override
    public String getDescription() {
        return "探测本机开发环境：JDK/Maven/Gradle/Node/Python/Git 的可执行路径与版本、"
                + "命令查找目录、项目环境探测结果（Python 虚拟环境解释器/uv/poetry、"
                + "Node 包管理器 npm/pnpm/yarn、构建包装器），以及命令执行的沙箱防护级别（进程级 Job Object，不做文件隔离）。"
                + "凡是『有没有装 X』『X 是什么版本』『命令为什么找不到』『沙箱为什么不生效』这类问题，"
                + "优先调用本工具，不要用 run_command 去试where / --version。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> tools = new HashMap<>();
        tools.put("type", "array");
        tools.put("description", "要探测的程序名列表，留空表示默认集合："
                + String.join("、", DEFAULT_PROGRAMS));
        Map<String, Object> item = new HashMap<>();
        item.put("type", "string");
        tools.put("items", item);
        props.put("tools", tools);

        Map<String, Object> versions = new HashMap<>();
        versions.put("type", "boolean");
        versions.put("description", "是否顺带查版本，默认 true。只要路径时传 false 可省时间");
        props.put("versions", versions);

        schema.put("properties", props);
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) {
                return ToolResult.fail("工作区上下文丢失");
            }
            Project project = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (project.getWorkspacePath() == null) {
                return ToolResult.fail("项目未绑定工作区");
            }
            Path workspace = Path.of(project.getWorkspacePath());

            boolean withVersions = !arguments.has("versions") || arguments.get("versions").asBoolean(true);
            List<String> programs = requestedPrograms(arguments);

            StringBuilder sb = new StringBuilder();
            sb.append("工作区: ").append(workspace).append('\n');
            sb.append("项目环境: ")
                    .append(com.capsule.agentkey.verify.ProjectEnvironment.describe(workspace))
                    .append('\n');
            sb.append("系统: ").append(System.getProperty("os.name", ""))
                    .append(' ').append(System.getProperty("os.version", ""))
                    .append(" / ").append(System.getProperty("os.arch", "")).append('\n');
            sb.append("当前用户: ").append(System.getProperty("user.name", "")).append('\n');
            sb.append("沙箱: ").append(sandboxState()).append('\n');

            List<Path> dirs = commandService.programSearchDirs();
            sb.append("命令查找目录: ");
            if (dirs.isEmpty()) {
                sb.append("(无)");
            } else {
                List<String> shown = new ArrayList<>();
                for (Path dir : dirs.subList(0, Math.min(dirs.size(), 6))) {
                    shown.add(dir.toString());
                }
                sb.append(String.join(" ; ", shown));
                if (dirs.size() > 6) {
                    sb.append(" … 等 ").append(dirs.size()).append(" 个");
                }
            }
            sb.append('\n');

            sb.append("\n工具链:\n");
            List<String> missing = new ArrayList<>();
            for (String program : programs) {
                Optional<Path> located = commandService.locateProgram(program);
                if (located.isEmpty()) {
                    missing.add(program);
                    sb.append("  ").append(program).append("  未找到\n");
                    continue;
                }
                sb.append("  ").append(program).append("  ").append(located.get());
                if (withVersions) {
                    String version = probeVersion(located.get(), program);
                    sb.append(version == null ? "  (版本查询超时或无输出)" : "  版本 " + version);
                }
                sb.append('\n');
            }
            if (!missing.isEmpty()) {
                sb.append("\n未找到: ").append(String.join("、", missing))
                        .append("。可用 JAVA_HOME / MAVEN_HOME 或 workspace.command.extra-path 指定目录后重启；")
                        .append("未找到的程序也不能作为命令执行（不在白名单或无法定位）。\n");
            }
            return ToolResult.ok(sb.toString());
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }

    /** 参数 tools 优先；去重并挡掉带路径的输入 */
    private List<String> requestedPrograms(JsonNode arguments) {
        JsonNode node = arguments.get("tools");
        if (node == null || !node.isArray() || node.isEmpty()) {
            return DEFAULT_PROGRAMS;
        }
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode item : node) {
            String name = item.asText("").trim();
            if (name.isEmpty() || name.contains("/") || name.contains("\\")) {
                continue;
            }
            names.add(name);
        }
        return names.isEmpty() ? DEFAULT_PROGRAMS : List.copyOf(names);
    }

    /** 沙箱能力：只做进程级防护（Job Object），不做文件隔离 */
    private String sandboxState() {
        return sandboxSettings == null ? "未知（沙箱配置未加载）" : sandboxSettings.describe();
    }

    /** 跑一次版本查询，取第一行有效输出。输出很小，直接等退出再读不会撑满管道 */
    private String probeVersion(Path executable, String program) {
        String flag = VERSION_FLAGS.getOrDefault(program, "--version");
        Process process = null;
        try {
            process = new ProcessBuilder(executable.toString(), flag)
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(VERSION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return null;
            }
            String text = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            for (String line : text.split("\\R")) {
                String trimmed = line.trim();
                if (!trimmed.isEmpty()) {
                    return trimmed.length() > 100 ? trimmed.substring(0, 100) : trimmed;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }
}
