package com.capsule.agentkey.agent.subtask;

import com.capsule.agentkey.tool.BaseTool;
import com.capsule.agentkey.tool.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code delegate_subtasks} 的合成工具定义（R7c）。
 *
 * <p>本工具<b>不注册进 ToolRegistry</b>：它没有普通工具的执行语义，
 * 由 {@code AgentOrchestrator} 在工具循环最前面拦截，交给
 * {@link SubtaskRunCoordinator} 按连续只读批有界并行执行，其余批次保持串行。
 *
 * <p>每个子任务必须带稳定 id、明确目标与验收契约（工件断言或验证要求），
 * 避免把没有证据的自然语言结论伪装成已完成交付。
 */
public class DelegateSubtasksTool implements BaseTool {

    @Override
    public String getName() {
        return SubtaskSpec.TOOL_NAME;
    }

    @Override
    public String getDescription() {
        return "把一个大任务拆成最多 4 个子任务，每个子任务在独立子 Run 中执行并按验收契约验收。"
                + "准入：只有存在至少两个相互独立的读取目标，或需要 EXPLORE 与 REVIEW 交叉验证时才委派；"
                + "单文件、单问题、无需交叉核对的只读调查请自己直接完成。"
                + "委派会创建独立 child Run，简单任务委派是负收益。"
                + "本工具必须是本轮唯一的工具调用；连续的 EXPLORE / REVIEW 只读子任务会在同一批中执行，"
                + "服务端可让该批最多 2 路并行，调用方不得假设它们逐个串行完成。"
                + "IMPLEMENT 与前后只读批保持串行，前一批全部验收后才启动后一批。"
                + "每个子任务必须提供稳定 id、明确 objective 与 acceptance；没有验收契约的子任务不会被接受。"
                + "role 决定子任务权限：EXPLORE / REVIEW 只读（只能用 report 验收，不能写文件、不能跑命令），"
                + "IMPLEMENT 可写（用 artifacts 或 requireVerify 验收，且权限不会超过父任务）。"
                + "failurePolicy 可选：REQUIRED（默认，失败则阻断整批委派）或 OPTIONAL（失败记错误、继续后续子任务）。"
                + "contextBrief 可选：给子任务的精选事实摘要，不要拷贝整段对话。"
                + "工具返回的 facts 数组是唯一事实源：最终答案中的常量名、字面值与行号必须逐字复制 "
                + "facts[].value，不得改写大小写或字符顺序；factsComplete=false 表示子任务未产出结构化事实，"
                + "此时必须先 read_file 自行核对再作答，不能只凭 summary 摘抄。第一版不支持子任务再委派。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> subtask = new HashMap<>();
        subtask.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> id = new HashMap<>();
        id.put("type", "string");
        id.put("description", "稳定唯一的子任务 id：字母/数字/下划线/短横线，最长 40");
        props.put("id", id);

        Map<String, Object> objective = new HashMap<>();
        objective.put("type", "string");
        objective.put("description", "子任务目标，最长 200 字，需能独立执行");
        props.put("objective", objective);

        Map<String, Object> role = new HashMap<>();
        role.put("type", "string");
        role.put("enum", List.of("EXPLORE", "REVIEW", "IMPLEMENT"));
        role.put("description", "角色：EXPLORE/REVIEW 只读调查（只能 report 验收），IMPLEMENT 可写（artifacts/requireVerify 验收）。缺省 EXPLORE");
        props.put("role", role);

        Map<String, Object> contextBrief = new HashMap<>();
        contextBrief.put("type", "string");
        contextBrief.put("description", "可选：给子任务的精选事实摘要，最长 4000 字；不要拷贝整段对话");
        props.put("contextBrief", contextBrief);

        Map<String, Object> failurePolicy = new HashMap<>();
        failurePolicy.put("type", "string");
        failurePolicy.put("enum", List.of("REQUIRED", "OPTIONAL"));
        failurePolicy.put("description", "可选：REQUIRED（默认）失败阻断整批委派；OPTIONAL 失败记错误、继续后续子任务");
        props.put("failurePolicy", failurePolicy);

        Map<String, Object> maxRounds = new HashMap<>();
        maxRounds.put("type", "integer");
        maxRounds.put("description", "可选：该子任务的工具轮次上限。不填则用角色默认（只读 12 / 可写 25）；"
                + "仅在任务明显比同角色常规任务更复杂时指定，且不能超过角色默认的 2 倍（只读最多 24 / 可写最多 50）");
        props.put("maxRounds", maxRounds);

        Map<String, Object> acceptance = new HashMap<>();
        acceptance.put("type", "object");
        Map<String, Object> acceptanceProps = new HashMap<>();
        Map<String, Object> artifacts = new HashMap<>();
        artifacts.put("type", "array");
        artifacts.put("description", "工件断言：工作区内的安全相对路径 + 文件必须包含的文本片段");
        Map<String, Object> artifact = new HashMap<>();
        artifact.put("type", "object");
        Map<String, Object> artifactProps = new HashMap<>();
        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "相对工作区根的文件路径，禁止绝对路径与 ..");
        artifactProps.put("path", path);
        Map<String, Object> expectedContains = new HashMap<>();
        expectedContains.put("type", "array");
        expectedContains.put("items", Map.of("type", "string"));
        expectedContains.put("description", "该文件中必须出现的文本片段，至少一条");
        artifactProps.put("expectedContains", expectedContains);
        artifact.put("properties", artifactProps);
        artifact.put("required", List.of("path", "expectedContains"));
        artifacts.put("items", artifact);
        acceptanceProps.put("artifacts", artifacts);
        Map<String, Object> requireVerify = new HashMap<>();
        requireVerify.put("type", "boolean");
        requireVerify.put("description", "是否要求子 Run 的最新验证为 PASSED 且覆盖最新文件变更");
        acceptanceProps.put("requireVerify", requireVerify);
        Map<String, Object> report = new HashMap<>();
        report.put("type", "boolean");
        report.put("description", "是否提交调查报告验收（只读角色必须且只能用此项）：正常完成并产出非空报告摘要即通过，不等同于构建通过");
        acceptanceProps.put("report", report);
        acceptance.put("properties", acceptanceProps);
        acceptance.put("description", "必填验收契约；至少包含一个工件断言、requireVerify=true 或 report=true");
        props.put("acceptance", acceptance);

        subtask.put("properties", props);
        subtask.put("required", List.of("id", "objective", "acceptance"));

        Map<String, Object> subtasks = new HashMap<>();
        subtasks.put("type", "array");
        subtasks.put("description", "按执行顺序排列的子任务，1-4 个");
        subtasks.put("items", subtask);

        Map<String, Object> schemaProps = new HashMap<>();
        schemaProps.put("subtasks", subtasks);
        schema.put("properties", schemaProps);
        schema.put("required", List.of("subtasks"));
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        return ToolResult.fail("delegate_subtasks 只能由父 Run 主循环拦截执行");
    }
}
