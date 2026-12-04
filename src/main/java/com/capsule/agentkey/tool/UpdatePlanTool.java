package com.capsule.agentkey.tool;

import com.capsule.agentkey.agent.run.PlanEvidenceService;
import com.capsule.agentkey.agent.run.PlanStep;
import com.capsule.agentkey.agent.run.RunContext;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 第六十八批 A1：任务计划工具。
 *
 * 模型处理多步任务时先提交步骤清单，执行中再逐步更新每个步骤的状态；
 * 计划只写内存（WorkspaceContext），由 ReAct 循环推给前端，不碰文件系统，
 * 因此三档工作权限都可见。
 *
 * <p>R7c：步骤可携带可选的稳定 {@code id} 与确定性验收契约 {@code acceptance}。
 * 没有契约的旧步骤完全保持原行为；带契约的步骤额外要求：
 * <ul>
 *   <li>id 稳定、唯一、格式受限；</li>
 *   <li>验收契约在步骤开始后不可改写或删除，带契约的步骤也不能整步移除；</li>
 *   <li>从未开始的 pending 步骤有一个「声明期修正窗口」：可在进入 in_progress 前修正写错的断言；</li>
 *   <li>同一条文件不允许由不同步骤分别声明不同断言（声明期拒绝，避免收口时必然自相矛盾）；</li>
 *   <li>首次提交不能直接 completed，已完成步骤不能重新打开；</li>
 *   <li>无契约的过程步骤可以被移除，但会在工具返回与日志中留痕，便于识别「删步骤通关」；</li>
 *   <li>任务规格预置了交付契约时，覆盖到的文件断言以规格为准——模型只推进，不能自拟判分标准；</li>
 *   <li>每次进入 completed 都同步核对真实工件与验证覆盖版本，不满足则整次更新失败，
 *       保留上一份有效计划快照。</li>
 * </ul>
 */
@Component
@Slf4j
public class UpdatePlanTool implements BaseTool {

    /** 合法状态：待开始 / 进行中 / 已完成 / 已中止（Agent 放弃后自动标记后续步骤） */
    private static final Set<String> VALID_STATUS = Set.of("pending", "in_progress", "completed", "aborted");
    /** 步骤数量上限：避免模型把计划写成一份超长清单 */
    private static final int MAX_STEPS = 20;
    /** 单步标题长度上限（字符数） */
    private static final int MAX_TITLE_LENGTH = 80;
    /** 契约步骤 id 长度与字符集上限 */
    private static final int MAX_ID_LENGTH = 40;
    private static final Pattern ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");

    private final PlanEvidenceService planEvidenceService;

    /** 兼容手动装配（评测/单测）：没有工作区来源，契约步骤不会通过证据核对 */
    public UpdatePlanTool() {
        this(PlanEvidenceService.withoutWorkspace());
    }

    @Autowired
    public UpdatePlanTool(PlanEvidenceService planEvidenceService) {
        this.planEvidenceService = planEvidenceService == null
                ? PlanEvidenceService.withoutWorkspace() : planEvidenceService;
    }

    @Override
    public String getName() { return "update_plan"; }

    @Override
    public String getDescription() {
        return "提交或更新本轮任务的步骤计划。处理需要 3 步及以上的任务时，先调用本工具列出步骤，"
                + "再开始执行；每完成一步，再次调用本工具把该步状态改为 completed，并把下一步改为 in_progress。"
                + "单步问答或闲聊不需要调用。同一时间最多只能有一个步骤为 in_progress。"
                + "如需按真实文件证据验收某一步，可为该步提供稳定 id 与 acceptance；"
                + "带 acceptance 的步骤必须先经过 in_progress，且 completed 时系统会核对工件内容与验证结果。"
                + "计划需要调整时直接重新提交完整步骤清单：无契约的步骤可以移除，"
                + "带 acceptance 的步骤不能删除或改写；但从未开始的 pending 步骤，"
                + "可以在进入 in_progress 前修正写错的验收断言。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");

        Map<String, Object> step = new HashMap<>();
        step.put("type", "object");
        Map<String, Object> stepProps = new HashMap<>();

        Map<String, Object> title = new HashMap<>();
        title.put("type", "string");
        title.put("description", "步骤标题，简洁描述这一步要做什么，不超过 80 字");
        stepProps.put("title", title);

        Map<String, Object> status = new HashMap<>();
        status.put("type", "string");
        status.put("enum", List.of("pending", "in_progress", "completed", "aborted"));
        status.put("description", "步骤状态：pending 待开始 / in_progress 进行中 / completed 已完成 / aborted 已中止（Agent 放弃后自动标记后续步骤）");
        stepProps.put("status", status);

        Map<String, Object> id = new HashMap<>();
        id.put("type", "string");
        id.put("description", "可选的稳定步骤 id（字母/数字/下划线/短横线，最长 40）；带 acceptance 时必填，后续更新必须复用同一 id");
        stepProps.put("id", id);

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
        requireVerify.put("description", "是否要求最新一次验证为 PASSED 且覆盖最新文件变更");
        acceptanceProps.put("requireVerify", requireVerify);
        acceptance.put("properties", acceptanceProps);
        acceptance.put("description", "可选验收契约；至少包含一个工件断言或 requireVerify=true");
        stepProps.put("acceptance", acceptance);

        step.put("properties", stepProps);
        step.put("required", List.of("title", "status"));

        Map<String, Object> steps = new HashMap<>();
        steps.put("type", "array");
        steps.put("description", "任务步骤清单，按执行顺序排列，1-20 步");
        steps.put("items", step);

        Map<String, Object> props = new HashMap<>();
        props.put("steps", steps);
        schema.put("properties", props);
        schema.put("required", List.of("steps"));
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        JsonNode stepsNode = arguments.path("steps");
        if (!stepsNode.isArray() || stepsNode.isEmpty()) {
            return ToolResult.fail("steps 必须是非空数组，包含 1-20 个步骤");
        }
        if (stepsNode.size() > MAX_STEPS) {
            return ToolResult.fail("步骤过多：最多 " + MAX_STEPS + " 步，当前 " + stepsNode.size() + " 步");
        }

        WorkspaceContext ctx = WorkspaceContext.get();
        if (ctx == null) {
            return ToolResult.fail("工作区上下文丢失，无法记录计划");
        }

        List<PlanStep> previous = ctx.plan();
        Map<String, PlanStep> previousById = new HashMap<>();
        for (PlanStep step : previous) {
            if (step.id() != null) {
                previousById.put(step.id(), step);
            }
        }

        List<PlanStep> steps = new ArrayList<>();
        Set<String> seenIds = new HashSet<>();
        List<String> correctedStepIds = new ArrayList<>();
        List<String> overriddenPaths = new ArrayList<>();
        List<Integer> truncatedSteps = new ArrayList<>();
        int inProgress = 0;
        for (int i = 0; i < stepsNode.size(); i++) {
            JsonNode node = stepsNode.get(i);
            String title = node.path("title").asText("").trim();
            if (title.isEmpty()) {
                return ToolResult.fail("第 " + (i + 1) + " 步缺少标题");
            }
            if (title.length() > MAX_TITLE_LENGTH) {
                // 子智能体实测会把整段目标抄成标题；截断而不是整次失败，避免一步写错让整份计划白提交
                log.warn("第 {} 步标题超过 {} 字，已截断：{}", i + 1, MAX_TITLE_LENGTH, title);
                truncatedSteps.add(i + 1);
                title = title.substring(0, MAX_TITLE_LENGTH).trim();
            }
            String status = node.path("status").asText("").trim();
            if (!VALID_STATUS.contains(status)) {
                return ToolResult.fail("第 " + (i + 1) + " 步状态非法：" + status
                        + "，只能是 pending / in_progress / completed / aborted");
            }
            if ("in_progress".equals(status)) {
                inProgress++;
            }

            String id = node.path("id").asText("").trim();
            if (id.isEmpty()) {
                id = null;
            }
            PlanStep.Acceptance acceptance;
            try {
                acceptance = parseAcceptance(node.get("acceptance"), i);
            } catch (IllegalArgumentException e) {
                return ToolResult.fail(e.getMessage());
            }
            // 任务规格预置的交付契约优先：被规格覆盖的文件，断言文本以规格为准，
            // 模型不能自拟（自拟软了等于放水，硬了等于把自己锁死在不可满足的断言上）
            if (acceptance != null && ctx.runContext().hasTaskContract()) {
                acceptance = applyTaskContract(acceptance, ctx.runContext().taskContract(), overriddenPaths);
            }

            if (id != null) {
                if (id.length() > MAX_ID_LENGTH) {
                    return ToolResult.fail("第 " + (i + 1) + " 步 id 超过 " + MAX_ID_LENGTH + " 个字符");
                }
                if (!ID_PATTERN.matcher(id).matches()) {
                    return ToolResult.fail("第 " + (i + 1) + " 步 id 只允许字母、数字、下划线和短横线：" + id);
                }
                if (!seenIds.add(id)) {
                    return ToolResult.fail("步骤 id 重复：" + id + "，每个步骤必须使用唯一且稳定的 id");
                }
            }
            if (acceptance != null && id == null) {
                return ToolResult.fail("第 " + (i + 1) + " 步声明了验收契约，必须同时提供稳定的 id");
            }

            ToolResult contractError = validateContractTransition(id, status, acceptance,
                    previousById, ctx, correctedStepIds);
            if (contractError != null) {
                return contractError;
            }
            steps.add(new PlanStep(title, status, id, acceptance));
        }
        if (inProgress > 1) {
            return ToolResult.fail("同一时间最多只能有一个进行中的步骤，当前有 " + inProgress + " 个");
        }

        ToolResult conflictError = validateNoConflictingAssertions(steps, previousById);
        if (conflictError != null) {
            return conflictError;
        }

        // 带契约的步骤一律不允许整步移除（不论是否已完成），否则等于绕过验收审计
        for (PlanStep old : previous) {
            if (old.id() != null && old.hasContract() && !seenIds.contains(old.id())) {
                return ToolResult.fail("步骤 " + old.id() + " 带验收契约，不能从计划中移除；"
                        + "契约声明后不可删除或改写，若该步确实不做，请标记为 aborted 并如实收口");
            }
        }

        // 无契约的过程步骤允许移除（读/查/验证这类动作随实现调整很正常），但必须留痕：
        // 完成率 = completed / 总步数，删掉欠账步骤会直接抬高完成率，日志与返回值要能追溯
        List<PlanStep> removed = removedWithoutContract(previous, steps);
        if (!removed.isEmpty()) {
            log.warn("计划移除 {} 个无契约步骤：{}", removed.size(), describeRemoved(removed));
        }

        // 契约提交后不可修改：若首次声明就把断言写成文件里根本不存在的文本，模型可能陷入
        // 「改不了、作废又算未完成」的死局。这里在声明当场核对并与结果一起返回告警——不阻断，
        // 因为「先声明目标文本、再实现它」是合法流程；但若是读取类步骤写错了断言，模型能立刻看到并改正。
        List<PlanStep> newlyDeclared = steps.stream()
                .filter(s -> s.id() != null && s.hasContract() && !previousById.containsKey(s.id()))
                .toList();
        List<PlanEvidenceService.Issue> declarationWarnings =
                planEvidenceService.checkDeclaration(ctx.runContext(), newlyDeclared);

        // 每次提交 completed 都重新核对真实证据；不满足时整次更新失败，保留上一份有效快照
        List<PlanEvidenceService.Issue> issues =
                planEvidenceService.checkCompleted(ctx.runContext(), steps);
        if (!issues.isEmpty()) {
            return ToolResult.fail("计划完成证据不满足：" + describeIssues(issues) + nextAction(issues, steps));
        }

        ctx.setPlan(steps);
        for (PlanStep step : steps) {
            if (step.id() != null && !"pending".equals(step.status())) {
                ctx.runContext().markPlanStepStarted(step.id());
            }
        }

        int done = (int) steps.stream().filter(s -> "completed".equals(s.status())).count();
        log.info("任务计划已更新：{} 步，已完成 {} 步", steps.size(), done);
        String message = "计划已更新：共 " + steps.size() + " 步，已完成 " + done + " 步";
        if (!correctedStepIds.isEmpty()) {
            message += "\n已在声明期修正契约：" + String.join("、", correctedStepIds)
                    + "（该步尚未开始；一旦进入 in_progress 契约即冻结，不能再改）";
        }
        if (!removed.isEmpty()) {
            message += "\n已移除 " + removed.size() + " 个无契约步骤：" + describeRemoved(removed)
                    + "\n（移除会减少总步数并可能抬高完成率；评测会记录这一步，请不要用它代替真实完成）";
        }
        if (!overriddenPaths.isEmpty()) {
            message += "\n以下文件的验收断言以任务规格为准（已替换你声明的文本，规格断言不可改写）："
                    + String.join("、", new LinkedHashSet<>(overriddenPaths));
        }
        if (!truncatedSteps.isEmpty()) {
            StringBuilder list = new StringBuilder();
            for (int i = 0; i < truncatedSteps.size(); i++) {
                if (i > 0) {
                    list.append('、');
                }
                list.append(truncatedSteps.get(i));
            }
            message += "\n第 " + list + " 步标题超过 " + MAX_TITLE_LENGTH + " 字，已自动截断；"
                    + "后续请用 " + MAX_TITLE_LENGTH + " 字以内重新描述";
        }
        return ToolResult.ok(declarationWarnings.isEmpty()
                ? message
                : message + "\n" + describeDeclarationWarnings(declarationWarnings));
    }

    /**
     * 同一条文件被不同步骤声明不同断言时拒绝。
     *
     * <p>契约提交后不可修改，两条断言必须在收口时同时成立；模型之后只要再改一次该文件，
     * 就必然有一条永远无法满足，而带契约的步骤既不能删除也不能作废后重开，最终只能判未完成
     * （11-29 L3 实测的「契约死局」正属此类）。因此在声明期就拒绝，并给出可执行的替代写法。
     *
     * <p>只检查「至少一侧是本次新声明」的组合：历史快照里已经存在的冲突不再新增加锁，
     * 避免续跑时旧计划连一次 update_plan 都提交不了。
     */
    private ToolResult validateNoConflictingAssertions(List<PlanStep> steps,
                                                       Map<String, PlanStep> previousById) {
        Map<String, List<PlanStep>> byPath = new LinkedHashMap<>();
        for (PlanStep step : steps) {
            if (step.id() == null || !step.hasContract()) {
                continue;
            }
            for (PlanStep.Artifact artifact : step.acceptance().artifacts()) {
                byPath.computeIfAbsent(normalizePath(artifact.path()), k -> new ArrayList<>()).add(step);
            }
        }
        for (Map.Entry<String, List<PlanStep>> entry : byPath.entrySet()) {
            List<PlanStep> owners = entry.getValue();
            for (int i = 0; i < owners.size(); i++) {
                for (int j = i + 1; j < owners.size(); j++) {
                    PlanStep a = owners.get(i);
                    PlanStep b = owners.get(j);
                    if (a == b || (previousById.containsKey(a.id()) && previousById.containsKey(b.id()))) {
                        continue;
                    }
                    if (expectedFor(a, entry.getKey()).equals(expectedFor(b, entry.getKey()))) {
                        continue;
                    }
                    return ToolResult.fail("步骤 " + a.id() + " 与步骤 " + b.id() + " 对同一文件 "
                            + entry.getKey() + " 声明了不同的验收断言；契约提交后不可修改，"
                            + "两条断言必须在收口时同时成立，之后任何一次改动都会让其中一条永远无法满足。"
                            + "请把同一文件的断言合并到同一个步骤（放在最后修改该文件的那一步），"
                            + "或该步改用 requireVerify=true，由验证结果验收");
                }
            }
        }
        return null;
    }

    /** 某个步骤对指定文件声明的全部期望文本 */
    private static Set<String> expectedFor(PlanStep step, String normalizedPath) {
        Set<String> expected = new HashSet<>();
        for (PlanStep.Artifact artifact : step.acceptance().artifacts()) {
            if (normalizePath(artifact.path()).equals(normalizedPath)) {
                expected.addAll(artifact.expectedContains());
            }
        }
        return expected;
    }

    /** 归一化后的相对路径，用于判断两条断言是否指向同一文件 */
    private static String normalizePath(String path) {
        return RunContext.normalizeContractPath(path);
    }

    /**
     * 用任务规格预置的契约替换模型自拟的断言。
     *
     * <p>只替换被规格覆盖的文件，其余文件保持模型原文；替换是确定性的（同一路径永远得到同一段
     * 规格文本），所以重复提交不会触发「契约不可修改」的拒绝。
     *
     * @param overriddenPaths 出参：本次真正被替换的文件路径（原文与规格不同）
     */
    private static PlanStep.Acceptance applyTaskContract(PlanStep.Acceptance acceptance,
                                                        Map<String, List<String>> taskContract,
                                                        List<String> overriddenPaths) {
        List<PlanStep.Artifact> artifacts = new ArrayList<>(acceptance.artifacts().size());
        boolean overridden = false;
        for (PlanStep.Artifact artifact : acceptance.artifacts()) {
            List<String> specText = taskContract.get(normalizePath(artifact.path()));
            if (specText == null) {
                artifacts.add(artifact);
                continue;
            }
            if (!specText.equals(artifact.expectedContains())) {
                overriddenPaths.add(normalizePath(artifact.path()));
                overridden = true;
            }
            artifacts.add(new PlanStep.Artifact(artifact.path(), specText));
        }
        return overridden ? new PlanStep.Acceptance(artifacts, acceptance.requireVerify()) : acceptance;
    }

    /** 上一版存在、本次提交中消失的无契约步骤（有 id 按 id 匹配，无 id 按标题匹配） */
    private static List<PlanStep> removedWithoutContract(List<PlanStep> previous, List<PlanStep> current) {
        Set<String> keptIds = new HashSet<>();
        Set<String> keptTitles = new HashSet<>();
        for (PlanStep step : current) {
            if (step.id() != null) {
                keptIds.add(step.id());
            }
            keptTitles.add(step.title());
        }
        List<PlanStep> removed = new ArrayList<>();
        for (PlanStep old : previous) {
            if (old.hasContract()) {
                continue;
            }
            boolean kept = old.id() != null ? keptIds.contains(old.id()) : keptTitles.contains(old.title());
            if (!kept) {
                removed.add(old);
            }
        }
        return removed;
    }

    private static String describeRemoved(List<PlanStep> removed) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(5, removed.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("；");
            }
            PlanStep step = removed.get(i);
            sb.append(step.id() == null ? step.title() : step.id() + "：" + step.title());
            sb.append("（").append(step.status()).append("）");
        }
        if (removed.size() > limit) {
            sb.append("；另有 ").append(removed.size() - limit).append(" 个");
        }
        return sb.toString();
    }

    /**
     * 拒绝时的可执行指引。
     *
     * <p>只给原因不够：模型容易陷入「试错—被拒—再试错」的循环，最后忘记收口。
     * 实测 L1 r03：verify 步骤被拒后，模型转去折腾编译输出路径，此后再没回到 update_plan，
     * 计划停在 6/7。所以把「下一步做什么」和「还差哪几步」直接写进返回值里，
     * 让收口责任落在工具响应上，而不是依赖模型自己记住。
     */
    private String nextAction(List<PlanEvidenceService.Issue> issues, List<PlanStep> steps) {
        boolean needsVerify = issues.stream().anyMatch(i ->
                PlanEvidenceService.ISSUE_STALE.equals(i.kind()) || i.message().contains("验证"));
        StringBuilder sb = new StringBuilder("\n下一步：");
        if (needsVerify) {
            sb.append("先执行验证（mvn test、javac 等构建命令，或 verify 工具），确认通过后再调用 update_plan；")
                    .append("若验证后文件又有改动，必须重新验证。");
        } else {
            sb.append("先按提示补齐缺失的工件内容，再调用 update_plan 重新提交。");
        }
        List<PlanStep> unfinished = steps.stream()
                .filter(s -> !"completed".equals(s.status()))
                .toList();
        if (!unfinished.isEmpty()) {
            sb.append("\n未完成步骤：");
            for (PlanStep s : unfinished) {
                sb.append("\n  - ").append(s.id() == null ? s.title() : s.id() + "：" + s.title());
            }
            sb.append("\n完成上述动作后请再次调用 update_plan 收口；已标记 completed 的文件不必重做。");
        }
        return sb.toString();
    }

    /**
     * 契约步骤的状态迁移与契约不可变性校验；无问题时返回 null。
     *
     * <p>唯一的例外是「声明期修正窗口」：步骤仍是 pending、且从未进入过 in_progress/completed，
     * 允许改写成真的满足不了的断言。一旦开始过就冻结，避免「被证据拒绝后改写断言再通关」。
     * 修正不允许顺手把该步标成 completed，也不允许删掉契约。
     */
    private ToolResult validateContractTransition(String id, String status,
                                                  PlanStep.Acceptance acceptance,
                                                  Map<String, PlanStep> previousById,
                                                  WorkspaceContext ctx,
                                                  List<String> correctedStepIds) {
        if (id == null) {
            return null;
        }
        PlanStep old = previousById.get(id);
        if (old == null) {
            if (acceptance != null && "completed".equals(status)) {
                return ToolResult.fail("步骤 " + id + " 首次提交不能直接为 completed，须先经过 in_progress");
            }
            return null;
        }
        if (old.hasContract()) {
            if (!old.acceptance().equals(acceptance)) {
                if (acceptance != null && inDeclarationWindow(old, status, ctx)) {
                    log.info("步骤 {} 在声明期修正验收契约（尚未开始）", id);
                    correctedStepIds.add(id);
                    return null;
                }
                return ToolResult.fail("步骤 " + id + " 的验收契约不可修改或删除；"
                        + "只有从未开始的 pending 步骤可在声明期修正契约，且修正时不能直接标 completed");
            }
            if ("completed".equals(old.status()) && !"completed".equals(status)) {
                return ToolResult.fail("已完成步骤 " + id + " 不能重新打开，以免绕过验收审计");
            }
        } else if (acceptance != null) {
            return ToolResult.fail("步骤 " + id + " 已存在且未声明验收契约，不能事后追加");
        }
        return null;
    }

    /** 声明期修正窗口：从未开始的 pending 步骤，改完契约仍只允许停留在 pending/in_progress */
    private static boolean inDeclarationWindow(PlanStep old, String newStatus, WorkspaceContext ctx) {
        return "pending".equals(old.status())
                && ("pending".equals(newStatus) || "in_progress".equals(newStatus))
                && !ctx.runContext().hasPlanStepStarted(old.id());
    }

    /** 契约声明告警：提醒模型在契约冻结前先核对文件真实内容，避免写出满足不了的断言 */
    private String describeDeclarationWarnings(List<PlanEvidenceService.Issue> issues) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(3, issues.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("；");
            }
            PlanEvidenceService.Issue issue = issues.get(i);
            if (issue.stepId() != null) {
                sb.append('[').append(issue.stepId()).append("] ");
            }
            sb.append(issue.message());
        }
        if (issues.size() > limit) {
            sb.append("；另有 ").append(issues.size() - limit).append(" 条");
        }
        sb.append("\n提示：若这些步骤是要产出该内容，可忽略本条；若是读取类步骤写错了断言，")
                .append("请现在就 read_file 核对真实内容并改正——契约提交后不可修改。");
        return sb.toString();
    }

    /** 解析可选的验收契约；格式非法时抛出带用户可读信息的 IllegalArgumentException */
    private PlanStep.Acceptance parseAcceptance(JsonNode node, int index) {
        return com.capsule.agentkey.agent.run.PlanAcceptanceParser.parse(node,
                "第 " + (index + 1) + " 步");
    }

    private String describeIssues(List<PlanEvidenceService.Issue> issues) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(3, issues.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("；");
            }
            PlanEvidenceService.Issue issue = issues.get(i);
            if (issue.stepId() != null) {
                sb.append('[').append(issue.stepId()).append("] ");
            }
            sb.append(issue.message());
        }
        if (issues.size() > limit) {
            sb.append("；另有 ").append(issues.size() - limit).append(" 条证据问题");
        }
        return sb.toString();
    }
}
