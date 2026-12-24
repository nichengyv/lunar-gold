package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.BackgroundCommandService;
import com.capsule.agentkey.service.BackgroundCommandService.LogResult;
import com.capsule.agentkey.service.BackgroundCommandService.TaskView;
import com.capsule.agentkey.service.ProjectService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * M2：后台命令管理工具（开发服务器、watch、交互式命令）。
 *
 * <p>单个多动作工具覆盖 start / logs / status / list / input / stop，避免增加过多工具定义；
 * 启动复用 CommandService 的白名单/Shell 策略与工作区校验，停止时清理整棵进程树与端口占用。</p>
 */
@Component
@Slf4j
public class BackgroundCommandTool implements BaseTool {

    private static final String SIDE_EFFECT_NOTICE =
            "后台命令可能持续修改工作区文件、占用端口或访问外部服务，不纳入自动撤回；"
                    + "任务结束或不再需要时请调用 background_command(action=stop) 停止。";

    private final ProjectService projectService;
    private final BackgroundCommandService backgroundCommandService;

    public BackgroundCommandTool(ProjectService projectService,
                                 BackgroundCommandService backgroundCommandService) {
        this.projectService = projectService;
        this.backgroundCommandService = backgroundCommandService;
    }

    @Override
    public String getName() {
        return "background_command";
    }

    @Override
    public Capability requiredCapability() {
        return Capability.COMMAND_EXEC;
    }

    @Override
    public String getDescription() {
        return "管理后台长驻命令（开发服务器、watch、交互式命令）：action=start 启动；"
                + "logs 读取增量输出；status 查看状态/端口/退出码；list 列出当前工作区任务；"
                + "input 向运行中的命令写入一行输入；stop 停止任务并清理子进程树与端口占用。"
                + "只读、一次性的构建或测试请用 run_command。启动命令遵循与 run_command 相同的白名单/Shell 策略；"
                + "任务会持续占用进程和端口，完成后务必调用 action=stop，不要留着不管。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> action = new HashMap<>();
        action.put("type", "string");
        action.put("enum", List.of("start", "logs", "status", "list", "input", "stop"));
        action.put("description", "start=启动；logs=读取输出；status=查看单个任务；list=列出任务；"
                + "input=写入一行输入；stop=停止并清理进程与端口");
        props.put("action", action);

        Map<String, Object> command = new HashMap<>();
        command.put("type", "string");
        command.put("description", "action=start 时的完整命令行，如 'npm run dev'、'python -u app.py'");
        props.put("command", command);

        Map<String, Object> cwd = new HashMap<>();
        cwd.put("type", "string");
        cwd.put("description", "action=start 时相对工作区根目录的执行目录，如 'frontend'；留空表示根目录");
        props.put("cwd", cwd);

        Map<String, Object> taskId = new HashMap<>();
        taskId.put("type", "string");
        taskId.put("description", "任务 ID（logs/status/input/stop 必填），start 返回如 bg-1");
        props.put("taskId", taskId);

        Map<String, Object> offset = new HashMap<>();
        offset.put("type", "integer");
        offset.put("description", "action=logs 时的起始字符偏移；留空返回最近输出，"
                + "之后传上次返回的 nextOffset 可增量读取");
        props.put("offset", offset);

        Map<String, Object> input = new HashMap<>();
        input.put("type", "string");
        input.put("description", "action=input 时要写入命令 stdin 的文本（自动补换行），如交互式确认 'y'");
        props.put("input", input);

        Map<String, Object> reason = new HashMap<>();
        reason.put("type", "string");
        reason.put("description", "为什么要执行该后台操作（会展示给用户），如「启动开发服务器验证页面」");
        props.put("reason", reason);

        schema.put("properties", props);
        schema.put("required", new String[]{"action"});
        return schema;
    }

    @Override
    public String preflight(JsonNode arguments) {
        String action = arguments.path("action").asText("").trim().toLowerCase(Locale.ROOT);
        if (!"start".equals(action)) {
            return null;
        }
        WorkspaceContext ctx = WorkspaceContext.get();
        if (ctx == null) {
            return null;
        }
        try {
            Project project = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (project.getWorkspacePath() == null) {
                return null;
            }
            String command = arguments.path("command").asText("");
            String cwd = normalizedCwd(arguments.path("cwd").asText(null));
            backgroundCommandService.validateStart(project.getWorkspacePath(), command, cwd);
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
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
                return ToolResult.fail("项目未绑定工作区，请先在项目设置中选择文件夹");
            }
            String workspace = project.getWorkspacePath();
            String action = arguments.path("action").asText("").trim().toLowerCase(Locale.ROOT);
            return switch (action) {
                case "start" -> start(workspace, arguments);
                case "logs" -> logs(workspace, arguments);
                case "status" -> status(workspace, arguments);
                case "list" -> list(workspace);
                case "input" -> input(workspace, arguments);
                case "stop" -> stop(workspace, arguments);
                default -> ToolResult.fail("未知 action：" + action
                        + "，可用：start / logs / status / list / input / stop");
            };
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }

    private ToolResult start(String workspace, JsonNode arguments) {
        String command = arguments.path("command").asText("");
        String cwd = normalizedCwd(arguments.path("cwd").asText(null));
        TaskView task = backgroundCommandService.start(workspace, command, cwd);
        StringBuilder sb = new StringBuilder();
        sb.append("后台任务已启动\n");
        appendTaskHead(sb, task);
        sb.append("提示：用 background_command(action=logs, taskId=").append(task.taskId())
                .append(") 读取输出（之后带上返回的 nextOffset 可增量读取）；")
                .append("任务结束或不再需要时务必 action=stop 停止，避免残留进程和端口占用。");
        return withNotice(ToolResult.ok(sb.toString()));
    }

    private ToolResult logs(String workspace, JsonNode arguments) {
        String taskId = arguments.path("taskId").asText("");
        Long offset = arguments.has("offset") && arguments.get("offset").isNumber()
                ? arguments.get("offset").asLong() : null;
        LogResult result = backgroundCommandService.logs(taskId, workspace, offset, null);
        StringBuilder sb = new StringBuilder();
        sb.append("后台任务输出\n");
        appendTaskHead(sb, result.task());
        sb.append("输出偏移: ").append(offset == null ? "（最近输出）" : offset)
                .append(" → nextOffset=").append(result.nextOffset()).append('\n');
        if (result.lostEarlier()) {
            sb.append("[部分较早输出已超出缓冲区，以下为当前缓冲内容]\n");
        }
        if (result.trimmed()) {
            sb.append("[输出较长，仅返回末尾部分；可带 offset 分页读取]\n");
        }
        sb.append("输出:\n");
        sb.append(result.output().isBlank() ? "（暂无新输出）" : result.output());
        if (!result.output().endsWith("\n") && !result.output().isBlank()) {
            sb.append('\n');
        }
        return withNotice(ToolResult.ok(sb.toString()));
    }

    private ToolResult status(String workspace, JsonNode arguments) {
        String taskId = arguments.path("taskId").asText("");
        TaskView task = backgroundCommandService.status(taskId, workspace);
        StringBuilder sb = new StringBuilder();
        sb.append("后台任务状态\n");
        appendTaskHead(sb, task);
        sb.append("输出进度: 累计 ").append(task.totalChars()).append(" 字符，nextOffset=")
                .append(task.nextOffset()).append('\n');
        return withNotice(ToolResult.ok(sb.toString()));
    }

    private ToolResult list(String workspace) {
        List<TaskView> tasks = backgroundCommandService.list(workspace);
        StringBuilder sb = new StringBuilder();
        if (tasks.isEmpty()) {
            sb.append("当前工作区没有后台任务。");
            return ToolResult.ok(sb.toString());
        }
        sb.append("当前工作区后台任务（").append(tasks.size()).append(" 个）:\n");
        for (TaskView task : tasks) {
            sb.append("- ").append(task.taskId()).append("  ").append(task.state())
                    .append("  pid=").append(task.pid())
                    .append("  ").append(task.command());
            if (!task.ports().isEmpty()) {
                sb.append("  端口=").append(task.ports());
            }
            sb.append('\n');
        }
        return ToolResult.ok(sb.toString());
    }

    private ToolResult input(String workspace, JsonNode arguments) {
        String taskId = arguments.path("taskId").asText("");
        String text = arguments.path("input").asText("");
        TaskView task = backgroundCommandService.input(taskId, workspace, text);
        return withNotice(ToolResult.ok("已向后台任务 " + task.taskId() + " 写入输入（"
                + text.length() + " 字符）\n" + headLine(task)));
    }

    private ToolResult stop(String workspace, JsonNode arguments) {
        String taskId = arguments.path("taskId").asText("");
        TaskView task = backgroundCommandService.stop(taskId, workspace);
        LogResult tail = backgroundCommandService.logs(taskId, workspace, null, 2000);
        StringBuilder sb = new StringBuilder();
        sb.append("后台任务已停止并清理\n");
        appendTaskHead(sb, task);
        if (!tail.output().isBlank()) {
            sb.append("最近输出:\n").append(tail.output());
            if (!tail.output().endsWith("\n")) {
                sb.append('\n');
            }
        }
        return withNotice(ToolResult.ok(sb.toString()));
    }

    private void appendTaskHead(StringBuilder sb, TaskView task) {
        sb.append("taskId: ").append(task.taskId()).append('\n');
        sb.append("状态: ").append(task.state());
        if (task.running()) {
            sb.append(" (pid=").append(task.pid()).append("，已运行 ")
                    .append(task.durationMs()).append("ms)");
        } else {
            sb.append(" (exitCode=").append(task.exitCode()).append("，耗时 ")
                    .append(task.durationMs()).append("ms)");
        }
        sb.append('\n');
        sb.append("命令: ").append(task.command()).append('\n');
        sb.append("cwd: ").append(task.cwd() == null || task.cwd().isBlank() ? "." : task.cwd()).append('\n');
        if (!task.ports().isEmpty()) {
            sb.append("监听端口: ").append(task.ports()).append('\n');
        }
    }

    private String headLine(TaskView task) {
        return "状态: " + task.state() + "，pid=" + task.pid();
    }

    private ToolResult withNotice(ToolResult result) {
        result.setSideEffectNotice(SIDE_EFFECT_NOTICE);
        return result;
    }

    private String normalizedCwd(String cwd) {
        if (cwd == null || cwd.isBlank() || ".".equals(cwd) || "null".equalsIgnoreCase(cwd)) {
            return null;
        }
        return cwd;
    }
}
