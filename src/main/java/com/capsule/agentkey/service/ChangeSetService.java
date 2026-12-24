package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.AgentRun;
import com.capsule.agentkey.entity.AgentRunEvent;
import com.capsule.agentkey.entity.ChatMessage;
import com.capsule.agentkey.entity.PendingFileChange;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.repository.AgentRunEventRepository;
import com.capsule.agentkey.repository.AgentRunRepository;
import com.capsule.agentkey.repository.ChatMessageRepository;
import com.capsule.agentkey.repository.PendingFileChangeRepository;
import com.capsule.agentkey.repository.ProjectRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * P5-14：任务级 ChangeSet 聚合与交付。
 *
 * <p>不新增 Task/ChangeSet 表：以 Session 为任务边界，聚合现有
 * {@link PendingFileChange}、{@link AgentRun}、{@link AgentRunEvent} 与审批事件。
 * 验证/诊断状态只来自事件与 completion，不受用户「接受」动作影响。
 */
@Service
@Slf4j
public class ChangeSetService {

    private static final int MAX_RUNS = 50;
    private static final int MAX_CHANGES = 200;
    private static final int MAX_PROMPT_OUTPUT = 800;
    private static final Set<String> CONTINUABLE_STATUSES =
            Set.of("FAILED", "INCOMPLETE", "UNVERIFIED", "STOPPED");

    private final PendingFileChangeRepository changeRepo;
    private final AgentRunRepository runRepo;
    private final AgentRunEventRepository eventRepo;
    private final ChatMessageRepository messageRepo;
    private final ProjectRepository projectRepo;
    private final WorkspaceFileService workspaceFileService;
    private final ObjectMapper mapper;

    /** M3 blob 化：旧内容快照读取；Spring 自动注入，纯单测手工 new 时需 setBlobStore */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FileBlobStore blobStore;

    public ChangeSetService(PendingFileChangeRepository changeRepo,
                            AgentRunRepository runRepo,
                            AgentRunEventRepository eventRepo,
                            ChatMessageRepository messageRepo,
                            ProjectRepository projectRepo,
                            WorkspaceFileService workspaceFileService,
                            ObjectMapper mapper) {
        this.changeRepo = changeRepo;
        this.runRepo = runRepo;
        this.eventRepo = eventRepo;
        this.messageRepo = messageRepo;
        this.projectRepo = projectRepo;
        this.workspaceFileService = workspaceFileService;
        this.mapper = mapper;
    }

    public void setBlobStore(FileBlobStore blobStore) {
        this.blobStore = blobStore;
    }

    // ---------------------------------------------------------------------
    // 交付视图
    // ---------------------------------------------------------------------

    @Transactional(readOnly = true)
    public ChangeSetView view(Long userId, Long sessionId, Long runIdFilter) {
        List<AgentRun> runs = new ArrayList<>(
                runRepo.findByUserIdAndParentRunIdIsNullAndSessionIdOrderByCreateTimeDescIdDesc(userId, sessionId));
        if (runIdFilter != null) {
            runs.removeIf(run -> !runIdFilter.equals(run.getId()));
        }
        if (runs.size() > MAX_RUNS) {
            runs = new ArrayList<>(runs.subList(0, MAX_RUNS));
        }

        List<PendingFileChange> changes = new ArrayList<>(
                changeRepo.findBySessionIdOrderByCreateTimeDescIdDesc(sessionId));
        if (changes.size() > MAX_CHANGES) {
            changes = new ArrayList<>(changes.subList(0, MAX_CHANGES));
        }
        Long projectId = runs.isEmpty()
                ? (changes.isEmpty() ? null : changes.get(0).getProjectId())
                : runs.get(0).getProjectId();
        if (projectId == null) {
            projectId = changes.isEmpty() ? null : changes.get(0).getProjectId();
        }

        // 每个 Run 的摘要；变更先按 turnId 归属，第二轮补充计数
        Map<String, RunAggregate> aggregates = new LinkedHashMap<>();
        Set<String> filteredTurns = new LinkedHashSet<>();
        for (AgentRun run : runs) {
            RunAggregate aggregate = parseRun(run);
            aggregates.put(run.getId().toString(), aggregate);
            if (aggregate.turnId != null && !aggregate.turnId.isBlank()) {
                filteredTurns.add(aggregate.turnId);
            }
        }

        List<ChangeView> changeViews = new ArrayList<>();
        for (PendingFileChange change : changes) {
            RunAggregate owner = findRunByTurn(aggregates, change.getTurnId());
            if (runIdFilter != null && (owner == null || !runIdFilter.equals(owner.run.getId()))) {
                continue;
            }
            Long runId = owner == null ? null : owner.run.getId();
            changeViews.add(new ChangeView(
                    change.getId(), runId, change.getTurnId(), change.getFilePath(), change.getAction(),
                    change.getSource(), change.getAdditions(), change.getDeletions(), change.getDiffText(),
                    change.getStatus(), change.getCreateTime(), change.getRevertUnsupportedReason()));
            if (owner != null) {
                owner.files++;
                owner.additions += nullSafe(change.getAdditions());
                owner.deletions += nullSafe(change.getDeletions());
            }
        }

        List<RunView> runViews = new ArrayList<>();
        for (RunAggregate aggregate : aggregates.values()) {
            runViews.add(aggregate.toView());
        }

        RunAggregate candidate = selectCandidate(aggregates.values());
        VerificationView verification;
        if (candidate == null) {
            verification = missingVerification();
        } else if (candidate.verification != null) {
            verification = candidate.verification;
        } else {
            verification = fromCompletion(candidate.completion, candidate.run.getId(), candidate.turnId);
        }
        String status = resolveStatus(runViews, candidate, verification, changeViews);
        boolean accepted = !changeViews.isEmpty()
                && changeViews.stream().allMatch(c -> "ACCEPTED".equals(c.status()));

        Totals totals = totals(changeViews);
        ApprovalSummary approvals = mergeApprovals(aggregates.values());
        String continuePrompt = buildContinuePrompt(status, candidate, verification, changeViews, sessionId);

        return new ChangeSetView(sessionId, projectId, runIdFilter, status, statusLabel(status), accepted,
                verification, approvals, totals, runViews, changeViews, continuePrompt);
    }

    private RunAggregate parseRun(AgentRun run) {
        RunAggregate aggregate = new RunAggregate(run);
        JsonNode request = parse(run.getRequestJson());
        if (request != null) {
            aggregate.prompt = request.path("prompt").asText("");
            aggregate.turnId = blankToNull(request.path("turnId").asText(""));
        }
        JsonNode result = parse(run.getResultJson());
        if (result != null) {
            aggregate.completion = parseCompletion(result);
        }

        List<AgentRunEvent> events;
        try {
            events = eventRepo.findByRunIdOrderBySeqAsc(run.getId());
        } catch (Exception e) {
            log.warn("读取 Run 事件失败，降级为空摘要: runId={}, {}", run.getId(), e.getMessage());
            events = List.of();
        }
        Map<String, ApprovalItem> approvalItems = new LinkedHashMap<>();
        for (AgentRunEvent event : events) {
            JsonNode payload = parse(event.getPayload());
            if (payload == null) {
                continue;
            }
            switch (event.getEventType()) {
                case COMPLETION -> aggregate.completion = parseCompletion(payload);
                case VERIFY -> aggregate.verification = parseVerification(payload, run.getId());
                case DIAGNOSTICS -> aggregate.diagnostics = parseDiagnostics(payload);
                case APPROVAL_REQUESTED -> {
                    String approvalId = payload.path("approvalId").asText("");
                    if (!approvalId.isBlank()) {
                        approvalItems.put(approvalId, new ApprovalItem(approvalId,
                                blankToNull(payload.path("tool").asText("")), null,
                                run.getId(), aggregate.turnId));
                    }
                }
                case APPROVAL_RESOLVED -> {
                    String approvalId = payload.path("approvalId").asText("");
                    ApprovalItem existing = approvalId.isBlank() ? null : approvalItems.get(approvalId);
                    if (existing != null) {
                        approvalItems.put(approvalId, new ApprovalItem(existing.approvalId(),
                                existing.tool(), blankToNull(payload.path("decision").asText("")),
                                existing.runId(), existing.turnId()));
                    } else if (!approvalId.isBlank()) {
                        approvalItems.put(approvalId, new ApprovalItem(approvalId, null,
                                blankToNull(payload.path("decision").asText("")),
                                run.getId(), aggregate.turnId));
                    }
                }
                default -> {
                    // 其他事件与交付摘要无关
                }
            }
        }
        aggregate.approvals = new ArrayList<>(approvalItems.values());
        if (aggregate.turnId == null && aggregate.verification != null) {
            aggregate.turnId = aggregate.verification.turnId();
        }
        if (aggregate.turnId == null && aggregate.diagnostics != null) {
            aggregate.turnId = aggregate.diagnostics.turnId();
        }
        return aggregate;
    }

    private CompletionView parseCompletion(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        return new CompletionView(
                blankToNull(node.path("status").asText("")),
                blankToNull(node.path("reason").asText("")),
                blankToNull(node.path("message").asText("")),
                node.has("filesChanged") ? node.path("filesChanged").asBoolean() : null);
    }

    private VerificationView parseVerification(JsonNode node, Long runId) {
        List<CommandView> commands = new ArrayList<>();
        JsonNode array = node.path("commands");
        if (array.isArray()) {
            for (JsonNode item : array) {
                commands.add(new CommandView(
                        text(item, "name"), text(item, "command"),
                        item.hasNonNull("exitCode") ? item.path("exitCode").asInt() : null,
                        item.has("timedOut") ? item.path("timedOut").asBoolean() : null,
                        item.has("required") ? item.path("required").asBoolean() : null,
                        text(item, "outputTail")));
            }
        }
        String status = text(node, "status");
        if (status == null) {
            return null;
        }
        return new VerificationView(status, verificationLabel(status), text(node, "message"),
                node.hasNonNull("runId") ? node.path("runId").asLong() : runId,
                blankToNull(text(node, "turnId")), text(node, "failureFingerprint"), commands);
    }

    private DiagnosticsView parseDiagnostics(JsonNode node) {
        List<Map<String, Object>> items = new ArrayList<>();
        JsonNode array = node.path("diagnostics");
        if (array.isArray()) {
            for (JsonNode item : array) {
                items.add(mapper.convertValue(item, new TypeReference<Map<String, Object>>() {
                }));
            }
        }
        return new DiagnosticsView(text(node, "provider"),
                node.has("available") ? node.path("available").asBoolean() : null,
                node.hasNonNull("analyzedFiles") ? node.path("analyzedFiles").asInt() : null,
                node.hasNonNull("totalCount") ? node.path("totalCount").asInt() : null,
                blankToNull(text(node, "turnId")), items);
    }

    private RunAggregate findRunByTurn(Map<String, RunAggregate> aggregates, String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return null;
        }
        for (RunAggregate aggregate : aggregates.values()) {
            if (turnId.equals(aggregate.turnId)) {
                return aggregate;
            }
        }
        return null;
    }

    private RunAggregate selectCandidate(Iterable<RunAggregate> aggregates) {
        RunAggregate fallback = null;
        for (RunAggregate aggregate : aggregates) {
            if (fallback == null) {
                fallback = aggregate;
            }
            if (aggregate.completion != null || aggregate.verification != null
                    || aggregate.diagnostics != null || aggregate.files > 0) {
                return aggregate;
            }
        }
        return fallback;
    }

    private String resolveStatus(List<RunView> runs, RunAggregate candidate,
                                 VerificationView verification, List<ChangeView> changes) {
        if (runs.isEmpty()) {
            return "EMPTY";
        }
        for (RunView run : runs) {
            if ("RUNNING".equals(run.state()) || "QUEUED".equals(run.state())) {
                return "RUNNING";
            }
        }
        for (RunView run : runs) {
            if ("WAITING_APPROVAL".equals(run.state())) {
                return "WAITING_APPROVAL";
            }
        }
        if (candidate == null) {
            return changes.isEmpty() ? "EMPTY" : "UNVERIFIED";
        }
        if ("CANCELLED".equals(candidate.run.getState().name())) {
            return "STOPPED";
        }
        if ("FAILED".equals(candidate.run.getState().name())) {
            return "FAILED";
        }
        String completionStatus = candidate.completion == null ? null : candidate.completion.status();
        if ("INCOMPLETE".equals(completionStatus)) {
            return "INCOMPLETE";
        }
        if ("UNVERIFIED".equals(completionStatus)) {
            return "UNVERIFIED";
        }
        boolean hasChanges = !changes.isEmpty();
        boolean allAccepted = hasChanges && changes.stream()
                .allMatch(c -> "ACCEPTED".equals(c.status()));
        if ("FAILED".equals(verification.status())) {
            return "FAILED";
        }
        if (hasChanges) {
            if ("PASSED".equals(verification.status())) {
                return allAccepted ? "ACCEPTED" : "VERIFIED";
            }
            return "UNVERIFIED";
        }
        return "COMPLETED";
    }

    private Totals totals(List<ChangeView> changes) {
        int additions = 0;
        int deletions = 0;
        int pending = 0;
        int accepted = 0;
        int reverted = 0;
        for (ChangeView change : changes) {
            additions += nullSafe(change.additions());
            deletions += nullSafe(change.deletions());
            switch (change.status() == null ? "" : change.status()) {
                case "PENDING" -> pending++;
                case "ACCEPTED" -> accepted++;
                case "REVERTED" -> reverted++;
                default -> {
                }
            }
        }
        return new Totals(changes.size(), additions, deletions, pending, accepted, reverted);
    }

    private ApprovalSummary mergeApprovals(Iterable<RunAggregate> aggregates) {
        List<ApprovalItem> items = new ArrayList<>();
        int requested = 0;
        int resolved = 0;
        for (RunAggregate aggregate : aggregates) {
            for (ApprovalItem item : aggregate.approvals) {
                items.add(item);
                requested++;
                if (item.decision() != null) {
                    resolved++;
                }
            }
        }
        return new ApprovalSummary(requested, resolved, items);
    }

    // ---------------------------------------------------------------------
    // 继续修复
    // ---------------------------------------------------------------------

    private String buildContinuePrompt(String status, RunAggregate candidate,
                                       VerificationView verification,
                                       List<ChangeView> changes, Long sessionId) {
        if (!CONTINUABLE_STATUSES.contains(status)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("继续修复上一个任务，沿用当前任务上下文，不要从头重做。\n");

        boolean evidence = false;
        if (candidate != null && candidate.prompt != null && !candidate.prompt.isBlank()) {
            sb.append("\n【原任务】\n").append(candidate.prompt.trim()).append('\n');
            evidence = true;
        }

        if (verification != null && !"PASSED".equals(verification.status())
                && verification.message() != null && !verification.message().isBlank()) {
            sb.append("\n【验证状态】").append(verification.label());
            sb.append("：").append(verification.message()).append('\n');
            evidence = true;
            int printed = 0;
            if (verification.commands() != null) {
                for (CommandView command : verification.commands()) {
                    if (printed >= 3) {
                        break;
                    }
                    boolean failed = command.timedOut() != null && command.timedOut()
                            || command.exitCode() != null && command.exitCode() != 0;
                    if (!failed) {
                        continue;
                    }
                    sb.append("- ").append(command.name() == null ? command.command() : command.name())
                            .append("（exit=").append(command.exitCode()).append("，timeout=")
                            .append(command.timedOut()).append("）\n");
                    if (command.outputTail() != null && !command.outputTail().isBlank()) {
                        sb.append("  输出尾部：").append(truncate(command.outputTail(), MAX_PROMPT_OUTPUT))
                                .append('\n');
                    }
                    printed++;
                }
            }
        }

        if (candidate != null && candidate.diagnostics != null
                && candidate.diagnostics.diagnostics() != null) {
            int printed = 0;
            for (Map<String, Object> item : candidate.diagnostics.diagnostics()) {
                if (printed >= 10) {
                    break;
                }
                Object severity = item.get("severity");
                if (severity == null || !"ERROR".equalsIgnoreCase(severity.toString())) {
                    continue;
                }
                sb.append("- 诊断：").append(value(item, "file"))
                        .append(':').append(value(item, "line"))
                        .append(' ').append(value(item, "message")).append('\n');
                printed++;
                evidence = true;
            }
        }

        List<String> unfinished = unfinishedPlanSteps(sessionId);
        if (!unfinished.isEmpty()) {
            sb.append("\n【未完成计划】\n");
            for (int i = 0; i < unfinished.size(); i++) {
                sb.append(i + 1).append(". ").append(unfinished.get(i)).append('\n');
            }
            evidence = true;
        }

        if (!evidence) {
            return "";
        }
        sb.append("\n请先确认当前工作区状态，再修改并重新验证；验证未通过不得声称完成。");
        return sb.toString();
    }

    private List<String> unfinishedPlanSteps(Long sessionId) {
        List<ChatMessage> messages;
        try {
            messages = messageRepo.findBySessionIdOrderByCreateTimeAsc(sessionId);
        } catch (Exception e) {
            return List.of();
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage message = messages.get(i);
            if (message.getRole() != ChatMessage.MessageRole.ASSISTANT || message.getTrace() == null) {
                continue;
            }
            JsonNode trace = parse(message.getTrace());
            if (trace == null) {
                continue;
            }
            JsonNode steps = trace.path("plan").path("steps");
            if (!steps.isArray()) {
                continue;
            }
            List<String> result = new ArrayList<>();
            for (JsonNode step : steps) {
                String stepStatus = step.path("status").asText("");
                if (!com.capsule.agentkey.agent.run.PlanStep.isActiveStatus(stepStatus)) {
                    continue;
                }
                String title = step.path("title").asText("");
                if (title.isBlank()) {
                    title = step.path("step").asText("");
                }
                if (title.isBlank()) {
                    title = step.path("content").asText("");
                }
                if (!title.isBlank()) {
                    result.add(title.trim());
                }
            }
            return result;
        }
        return List.of();
    }

    // ---------------------------------------------------------------------
    // 撤回与冲突检测
    // ---------------------------------------------------------------------

    @Transactional
    public RevertResult revertSingle(Long id, Long userId) {
        PendingFileChange change = changeRepo.findById(id).orElse(null);
        if (change == null) {
            return new RevertResult(false, 0, 0, 0,
                    List.of(new Conflict(id, null, "变更不存在")));
        }
        if (userId != null && change.getUserId() != null && !change.getUserId().equals(userId)) {
            return new RevertResult(false, 0, 0, 0,
                    List.of(new Conflict(id, change.getFilePath(), "无权操作该变更")));
        }
        if (!"PENDING".equals(change.getStatus())) {
            return new RevertResult(false, 0, 0,
                    "ACCEPTED".equals(change.getStatus()) ? 1 : 0,
                    List.of(new Conflict(id, change.getFilePath(),
                            "ACCEPTED".equals(change.getStatus()) ? "已接受的变更保留审计，不能撤回" : "该变更已处理")));
        }
        return applyReverts(List.of(change), 0);
    }

    @Transactional
    public RevertResult revertTurn(Long sessionId, String turnId, Long userId) {
        List<PendingFileChange> all = changeRepo.findBySessionIdOrderByCreateTimeDescIdDesc(sessionId);
        long accepted = all.stream()
                .filter(c -> turnId != null && turnId.equals(c.getTurnId()))
                .filter(c -> "ACCEPTED".equals(c.getStatus()))
                .count();
        List<PendingFileChange> pending = all.stream()
                .filter(c -> turnId != null && turnId.equals(c.getTurnId()))
                .filter(c -> "PENDING".equals(c.getStatus()))
                .toList();
        return applyReverts(pending, accepted);
    }

    @Transactional
    public RevertResult revertRun(Long sessionId, Long runId, Long userId) {
        AgentRun run = runRepo.findById(runId).orElse(null);
        if (run == null || !sessionId.equals(run.getSessionId())
                || (run.getUserId() != null && !run.getUserId().equals(userId))) {
            return new RevertResult(false, 0, 0, 0,
                    List.of(new Conflict(runId, null, "运行不存在或不属于当前任务")));
        }
        String turnId = resolveTurnId(run);
        if (turnId == null) {
            return new RevertResult(false, 0, 0, 0,
                    List.of(new Conflict(runId, null, "该运行缺少 turnId，无法按 Run 撤回")));
        }
        return revertTurn(sessionId, turnId, userId);
    }

    @Transactional
    public RevertResult revertSession(Long sessionId) {
        List<PendingFileChange> all = changeRepo.findBySessionIdOrderByCreateTimeDescIdDesc(sessionId);
        long accepted = all.stream().filter(c -> "ACCEPTED".equals(c.getStatus())).count();
        List<PendingFileChange> pending = all.stream()
                .filter(c -> "PENDING".equals(c.getStatus()))
                .toList();
        return applyReverts(pending, accepted);
    }

    @Transactional
    public RevertResult revertProject(Long projectId) {
        List<PendingFileChange> all = new ArrayList<>(changeRepo.findByProjectIdOrderByCreateTimeDesc(projectId));
        all.sort(Comparator
                .comparing(PendingFileChange::getCreateTime,
                        Comparator.nullsLast(Comparator.reverseOrder()))
                .thenComparing(PendingFileChange::getId, Comparator.reverseOrder()));
        long accepted = all.stream().filter(c -> "ACCEPTED".equals(c.getStatus())).count();
        List<PendingFileChange> pending = all.stream()
                .filter(c -> "PENDING".equals(c.getStatus()))
                .toList();
        return applyReverts(pending, accepted);
    }

    /** 撤回模拟中的虚拟文件状态；content 仅旧全文记录需要时加载，blob/patch 链只维护 hash */
    private static final class VirtualFile {
        boolean exists;
        String content;
        String hash;
    }

    /** 撤回计划中的一步：write / delete / noop / patch / blob */
    private static final class RevertPlan {
        final PendingFileChange change;
        final Path target;
        final String key;
        final String content;
        final boolean delete;
        final boolean noop;
        final List<FileInversePatch.Step> patchSteps;
        final String blobHash;

        private RevertPlan(PendingFileChange change, Path target, String key, String content,
                           boolean delete, boolean noop, List<FileInversePatch.Step> patchSteps,
                           String blobHash) {
            this.change = change;
            this.target = target;
            this.key = key;
            this.content = content;
            this.delete = delete;
            this.noop = noop;
            this.patchSteps = patchSteps;
            this.blobHash = blobHash;
        }

        static RevertPlan write(PendingFileChange change, Path target, String key, String content) {
            return new RevertPlan(change, target, key, content, false, false, null, null);
        }

        static RevertPlan delete(PendingFileChange change, Path target, String key) {
            return new RevertPlan(change, target, key, null, true, false, null, null);
        }

        static RevertPlan noop(PendingFileChange change, Path target, String key) {
            return new RevertPlan(change, target, key, null, false, true, null, null);
        }

        static RevertPlan patch(PendingFileChange change, Path target, String key,
                                List<FileInversePatch.Step> steps) {
            return new RevertPlan(change, target, key, null, false, false, steps, null);
        }

        static RevertPlan blob(PendingFileChange change, Path target, String key, String blobHash) {
            return new RevertPlan(change, target, key, null, false, false, null, blobHash);
        }

        boolean isPatch() {
            return patchSteps != null;
        }

        boolean isBlob() {
            return blobHash != null;
        }
    }

    /** 新路径：旧内容快照 blob 记录 */
    private static boolean isBlobChange(PendingFileChange change) {
        return change != null && change.getOldBlobHash() != null
                && !change.getOldBlobHash().isBlank();
    }

    /** 新路径：新建文件记录（不存 newContent，仅存 newHash） */
    private static boolean isBlobCreate(PendingFileChange change) {
        return change != null && "create".equalsIgnoreCase(change.getAction())
                && change.getOldBlobHash() == null && change.getOldContent() == null
                && change.getNewContent() == null
                && (change.getInversePatch() == null || change.getInversePatch().isBlank())
                && change.getNewHash() != null && !change.getNewHash().isBlank();
    }

    /** 旧路径（只读兼容）：大文件逆补丁记录 */
    private static boolean isPatchChange(PendingFileChange change) {
        return change != null && change.getOldBlobHash() == null
                && "modify".equalsIgnoreCase(change.getAction())
                && change.getOldContent() == null && change.getNewContent() == null
                && change.getInversePatch() != null && !change.getInversePatch().isBlank();
    }

    /**
     * 撤回一批变更（一个 turn / run / session / project 范围）。
     *
     * <p>先按“从新到旧”在虚拟文件状态上模拟完整撤回链并收集冲突；任一变更冲突或校验失败时
     * 整批不写入、状态不变。全部通过后先把写操作落到临时文件，再逐个原子提交；
     * 提交中途失败时按初始快照恢复已改文件并清理临时文件，避免出现部分撤回。</p>
     */
    private RevertResult applyReverts(List<PendingFileChange> pending, long skippedAccepted) {
        if (pending.isEmpty()) {
            return new RevertResult(true, 0, 0, (int) skippedAccepted, List.of());
        }
        List<Conflict> conflicts = new ArrayList<>();
        List<RevertPlan> plans = new ArrayList<>();
        Map<String, VirtualFile> virtualStates = new LinkedHashMap<>();
        Map<String, Boolean> initiallyExists = new LinkedHashMap<>();
        Map<String, Path> targets = new LinkedHashMap<>();
        Map<String, Path> roots = new LinkedHashMap<>();
        Map<String, String> relativePaths = new LinkedHashMap<>();
        Map<Long, Project> projectCache = new LinkedHashMap<>();

        for (PendingFileChange change : pending) {
            Project project = projectCache.get(change.getProjectId());
            if (!projectCache.containsKey(change.getProjectId())) {
                project = projectRepo.findById(change.getProjectId()).orElse(null);
                projectCache.put(change.getProjectId(), project);
            }
            if (project == null || project.getWorkspacePath() == null
                    || project.getWorkspacePath().isBlank()) {
                conflicts.add(new Conflict(change.getId(), change.getFilePath(), "项目或工作区路径不存在"));
                continue;
            }
            Path root = Paths.get(project.getWorkspacePath());
            Path file;
            try {
                file = workspaceFileService.resolveInWorkspace(root, change.getFilePath());
            } catch (Exception e) {
                conflicts.add(new Conflict(change.getId(), change.getFilePath(), "撤回失败：" + e.getMessage()));
                continue;
            }
            String relative = root.toAbsolutePath().normalize()
                    .relativize(file.toAbsolutePath().normalize()).toString().replace('\\', '/');
            String key = root.toAbsolutePath().normalize() + "|" + relative;
            targets.putIfAbsent(key, file);
            roots.putIfAbsent(key, root);
            relativePaths.putIfAbsent(key, relative);

            if (change.getRevertUnsupportedReason() != null
                    && !change.getRevertUnsupportedReason().isBlank()) {
                conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                        change.getRevertUnsupportedReason()));
                continue;
            }

            VirtualFile state = virtualStates.get(key);
            if (state == null) {
                state = new VirtualFile();
                boolean exists = Files.isRegularFile(file);
                state.exists = exists;
                if (exists) {
                    try {
                        state.hash = WorkspaceFileService.computeFileState(file).sha256();
                    } catch (Exception e) {
                        conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                                "读取文件失败：" + e.getMessage()));
                        continue;
                    }
                }
                virtualStates.put(key, state);
                initiallyExists.putIfAbsent(key, exists);
            }

            if (isBlobChange(change)) {
                String blobHash = change.getOldBlobHash();
                String oldHash = change.getOldHash();
                if (blobStore == null) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "旧内容快照服务不可用，无法撤回"));
                    continue;
                }
                if (oldHash != null && !oldHash.isBlank()
                        && !oldHash.equalsIgnoreCase(blobHash)) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "旧内容快照与编辑前 hash 不一致，无法撤回"));
                    continue;
                }
                if (!blobStore.exists(root, blobHash)) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "旧内容快照不存在，无法撤回"));
                    continue;
                }
                if ("delete".equalsIgnoreCase(change.getAction())) {
                    if (state.exists) {
                        if (state.hash != null && state.hash.equalsIgnoreCase(blobHash)) {
                            plans.add(RevertPlan.noop(change, file, key));
                        } else {
                            conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                                    "文件在 Agent 删除后被外部重建"));
                        }
                        continue;
                    }
                    plans.add(RevertPlan.blob(change, file, key, blobHash));
                    state.exists = true;
                    state.content = null;
                    state.hash = blobHash;
                    continue;
                }
                if (!state.exists) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "文件在 Agent 修改后被外部删除"));
                    continue;
                }
                if (change.getNewHash() == null || change.getNewHash().isBlank()
                        || state.hash == null || !state.hash.equalsIgnoreCase(change.getNewHash())) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "文件在 Agent 修改后被外部改动"));
                    continue;
                }
                plans.add(RevertPlan.blob(change, file, key, blobHash));
                state.exists = true;
                state.content = null;
                state.hash = blobHash;
                continue;
            }

            if (isBlobCreate(change)) {
                if (!state.exists) {
                    plans.add(RevertPlan.noop(change, file, key));
                    continue;
                }
                if (state.hash == null || !state.hash.equalsIgnoreCase(change.getNewHash())) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "文件在 Agent 新建后被外部修改"));
                    continue;
                }
                plans.add(RevertPlan.delete(change, file, key));
                state.exists = false;
                state.content = null;
                state.hash = null;
                continue;
            }

            if (isPatchChange(change)) {
                // 旧逆补丁记录只读兼容：仍然按 hash 链式校验，与新 blob 记录可以混合撤回
                if (!state.exists) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "文件在 Agent 修改后被外部删除"));
                    continue;
                }
                if (change.getNewHash() == null || change.getNewHash().isBlank()
                        || state.hash == null || !change.getNewHash().equalsIgnoreCase(state.hash)) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "文件在 Agent 修改后被外部改动"));
                    continue;
                }
                if (change.getOldHash() == null || change.getOldHash().isBlank()) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "逆补丁缺少编辑前 hash，无法校验撤回结果"));
                    continue;
                }
                FileInversePatch patch;
                try {
                    patch = FileInversePatch.parse(change.getInversePatch());
                } catch (Exception e) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "逆补丁记录损坏：" + e.getMessage()));
                    continue;
                }
                if (patch.steps().isEmpty()) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "逆补丁记录为空，无法撤回"));
                    continue;
                }
                plans.add(RevertPlan.patch(change, file, key, patch.revertSteps()));
                state.exists = true;
                state.content = null;
                state.hash = change.getOldHash();
                continue;
            }

            // 旧全文记录只读兼容（新建/修改/删除）
            if (change.getOldContent() == null) {
                if (!state.exists) {
                    plans.add(RevertPlan.noop(change, file, key));
                    continue;
                }
                if (!matchesContent(state, change.getNewContent())) {
                    conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                            "文件在 Agent 新建后被外部修改"));
                    continue;
                }
                plans.add(RevertPlan.delete(change, file, key));
                state.exists = false;
                state.content = null;
                state.hash = null;
                continue;
            }

            boolean deleteAction = "delete".equalsIgnoreCase(change.getAction());
            if (!state.exists && !deleteAction) {
                conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                        "文件在 Agent 修改后被外部删除"));
                continue;
            }
            if (state.exists && !matchesContent(state, change.getNewContent())) {
                conflicts.add(new Conflict(change.getId(), change.getFilePath(),
                        deleteAction ? "文件在 Agent 删除后被外部重建" : "文件在 Agent 修改后被外部改动"));
                continue;
            }
            plans.add(RevertPlan.write(change, file, key, change.getOldContent()));
            state.exists = true;
            state.content = change.getOldContent();
            state.hash = WorkspaceFileService.sha256Hex(
                    change.getOldContent() == null ? "" : change.getOldContent());
        }

        if (!conflicts.isEmpty()) {
            // 任一处外部改动/校验失败：整批不写，状态保持 PENDING
            return new RevertResult(false, 0, conflicts.size(), (int) skippedAccepted, conflicts);
        }

        Map<RevertPlan, Path> stagedTemps = new java.util.IdentityHashMap<>();
        List<Path> allTemps = new ArrayList<>();
        List<RevertPlan> executed = new ArrayList<>();
        Map<String, Path> backups = new LinkedHashMap<>();
        RevertPlan currentPlan = null;
        try {
            // 对所有会改动/删除的初始文件做备份（含大文件 blob/patch 路径），提交中途失败时恢复
            for (String key : targets.keySet()) {
                if (!Boolean.TRUE.equals(initiallyExists.get(key))) {
                    continue;
                }
                Path target = targets.get(key);
                if (!Files.isRegularFile(target)) {
                    continue;
                }
                Path backup = Files.createTempFile(target.getParent(), ".agentkey-revert-bak-", ".tmp");
                Files.copy(target, backup, StandardCopyOption.REPLACE_EXISTING);
                backups.put(key, backup);
                allTemps.add(backup);
            }
            // 先把所有写操作落到同目录临时文件，失败时磁盘尚未被改动
            Map<String, Path> lastTempByKey = new LinkedHashMap<>();
            for (RevertPlan plan : plans) {
                if (plan.noop || plan.delete) {
                    continue;
                }
                Path temp;
                if (plan.isBlob()) {
                    temp = blobStore.stageRestore(roots.get(plan.key), plan.blobHash, plan.target);
                } else if (plan.isPatch()) {
                    Path source = lastTempByKey.getOrDefault(plan.key, plan.target);
                    temp = workspaceFileService.stageInversePatch(source, plan.target, plan.patchSteps);
                } else {
                    temp = stageRevertTemp(plan.target, plan.content);
                }
                lastTempByKey.put(plan.key, temp);
                stagedTemps.put(plan, temp);
                allTemps.add(temp);
            }
            // 再逐个提交：写操作原子替换，删除操作直接删
            for (RevertPlan plan : plans) {
                currentPlan = plan;
                if (plan.noop) {
                    executed.add(plan);
                } else if (plan.delete) {
                    Files.deleteIfExists(plan.target);
                    executed.add(plan);
                } else {
                    commitRevert(stagedTemps.get(plan), plan.target);
                    executed.add(plan);
                }
            }
        } catch (Exception e) {
            Set<String> restoreKeys = new LinkedHashSet<>();
            for (RevertPlan done : executed) {
                restoreKeys.add(done.key);
            }
            if (currentPlan != null) {
                restoreKeys.add(currentPlan.key);
            }
            for (String key : restoreKeys) {
                Path backup = backups.get(key);
                if (backup != null && Files.exists(backup)) {
                    restoreFromBackup(targets.get(key), backup);
                } else if (Boolean.FALSE.equals(initiallyExists.get(key))) {
                    try {
                        Files.deleteIfExists(targets.get(key));
                    } catch (IOException ignored) {
                        // 忽略清理失败
                    }
                } else {
                    log.error("撤回失败后的回滚缺少备份，请人工检查 {}", targets.get(key));
                }
                workspaceFileService.rememberFileState(roots.get(key).toString(), relativePaths.get(key));
            }
            cleanupTemps(allTemps);
            Long failedId = currentPlan != null ? currentPlan.change.getId()
                    : plans.isEmpty() ? null : plans.get(0).change.getId();
            String failedPath = currentPlan != null ? currentPlan.change.getFilePath()
                    : plans.isEmpty() ? null : plans.get(0).change.getFilePath();
            log.warn("撤回失败并回滚 id={}, path={}: {}", failedId, failedPath, e.getMessage());
            List<Conflict> resultConflicts = new ArrayList<>(conflicts);
            resultConflicts.add(new Conflict(failedId, failedPath, "撤回失败，已回滚已修改文件：" + e.getMessage()));
            return new RevertResult(false, 0, 1, (int) skippedAccepted, resultConflicts);
        }
        cleanupTemps(allTemps);

        int count = 0;
        for (RevertPlan plan : plans) {
            plan.change.setStatus("REVERTED");
            changeRepo.save(plan.change);
            count++;
        }
        for (String key : relativePaths.keySet()) {
            workspaceFileService.rememberFileState(roots.get(key).toString(), relativePaths.get(key));
        }
        return new RevertResult(true, count, 0, (int) skippedAccepted, conflicts);
    }

    private boolean matchesContent(VirtualFile state, String expected) {
        if (!state.exists || expected == null) {
            return false;
        }
        if (state.content != null) {
            return sameContent(state.content, expected);
        }
        return state.hash != null
                && state.hash.equalsIgnoreCase(WorkspaceFileService.sha256Hex(expected));
    }

    /** 撤回写操作的临时文件；包可见便于测试故障注入 */
    void commitRevert(Path temp, Path target) throws IOException {
        moveReplacing(temp, target);
    }

    private static void moveReplacing(Path temp, Path target) throws IOException {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private Path stageRevertTemp(Path target, String content) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temp = Files.createTempFile(parent, ".agentkey-revert-", ".tmp");
        try {
            Files.writeString(temp, content == null ? "" : content, StandardCharsets.UTF_8,
                    StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
            return temp;
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // 忽略临时文件清理失败
            }
            throw e;
        }
    }

    private void restoreFromBackup(Path target, Path backup) {
        if (target == null || backup == null) {
            return;
        }
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(backup, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            log.error("大文件撤回失败后的备份恢复失败 {}: {}", target, e.getMessage());
        }
    }

    private void cleanupTemps(List<Path> temps) {
        for (Path temp : temps) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException cleanupError) {
                log.warn("临时文件清理失败 {}: {}", temp, cleanupError.getMessage());
            }
        }
    }

    private boolean sameContent(String current, String expected) {
        if (current == null || expected == null) {
            return false;
        }
        return normalize(current).equals(normalize(expected));
    }

    private String normalize(String content) {
        return content.replace("\r\n", "\n").replace('\r', '\n');
    }

    private String resolveTurnId(AgentRun run) {
        JsonNode request = parse(run.getRequestJson());
        if (request != null) {
            String turnId = blankToNull(request.path("turnId").asText(""));
            if (turnId != null) {
                return turnId;
            }
        }
        try {
            for (AgentRunEvent event : eventRepo.findByRunIdOrderBySeqAsc(run.getId())) {
                JsonNode payload = parse(event.getPayload());
                if (payload != null) {
                    String turnId = blankToNull(payload.path("turnId").asText(""));
                    if (turnId != null) {
                        return turnId;
                    }
                }
            }
        } catch (Exception ignored) {
            // 没有事件时按缺失处理
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // 解析与标签
    // ---------------------------------------------------------------------

    private JsonNode parse(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            log.debug("ChangeSet 解析 JSON 失败，按空处理: {}", e.getMessage());
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static int nullSafe(Integer value) {
        return value == null ? 0 : value;
    }

    private static String truncate(String value, int limit) {
        if (value == null) {
            return "";
        }
        String normalized = value.replace("\r\n", "\n").replace('\r', '\n');
        return normalized.length() <= limit ? normalized : normalized.substring(0, limit) + "…";
    }

    private static String value(Map<String, Object> item, String key) {
        Object value = item.get(key);
        return value == null ? "" : value.toString();
    }

    private static VerificationView missingVerification() {
        return new VerificationView("MISSING", "未验证", null, null, null, null, List.of());
    }

    private static String verificationLabel(String status) {
        if (status == null) {
            return "未验证";
        }
        return switch (status.toUpperCase(Locale.ROOT)) {
            case "PASSED" -> "验证通过";
            case "FAILED" -> "验证失败";
            case "NOT_CONFIGURED" -> "未配置验证";
            case "UNAVAILABLE" -> "验证不可用";
            case "DIAGNOSTICS_PASSED" -> "编译诊断通过";
            default -> "未验证";
        };
    }

    private static VerificationView fromCompletion(CompletionView completion, Long runId, String turnId) {
        if (completion == null || completion.reason() == null) {
            return missingVerification();
        }
        String status = switch (completion.reason()) {
            case "VERIFY_PASSED" -> "PASSED";
            case "VERIFY_FAILED", "DIAGNOSTICS_FAILED" -> "FAILED";
            case "VERIFY_NOT_CONFIGURED" -> "NOT_CONFIGURED";
            case "VERIFY_UNAVAILABLE" -> "UNAVAILABLE";
            case "DIAGNOSTICS_PASSED" -> "DIAGNOSTICS_PASSED";
            default -> "MISSING";
        };
        return new VerificationView(status, verificationLabel(status), completion.message(),
                runId, turnId, null, List.of());
    }

    private static String statusLabel(String status) {
        if (status == null) {
            return "暂无变更";
        }
        return switch (status) {
            case "RUNNING" -> "进行中";
            case "WAITING_APPROVAL" -> "待审批";
            case "STOPPED" -> "已停止";
            case "FAILED" -> "失败";
            case "INCOMPLETE" -> "未完成";
            case "UNVERIFIED" -> "未验证";
            case "VERIFIED" -> "验证通过";
            case "ACCEPTED" -> "用户已接受";
            case "COMPLETED" -> "已完成";
            default -> "暂无变更";
        };
    }

    // ---------------------------------------------------------------------
    // DTO / 内部聚合
    // ---------------------------------------------------------------------

    public record CommandView(String name, String command, Integer exitCode, Boolean timedOut,
                              Boolean required, String outputTail) {
    }

    public record VerificationView(String status, String label, String message, Long runId,
                                   String turnId, String failureFingerprint,
                                   List<CommandView> commands) {
    }

    public record ApprovalItem(String approvalId, String tool, String decision, Long runId, String turnId) {
    }

    public record ApprovalSummary(int requested, int resolved, List<ApprovalItem> items) {
    }

    public record CompletionView(String status, String reason, String message, Boolean filesChanged) {
    }

    public record DiagnosticsView(String provider, Boolean available, Integer analyzedFiles,
                                  Integer totalCount, String turnId, List<Map<String, Object>> diagnostics) {
    }

    public record RunView(Long runId, String turnId, String state, String prompt, LocalDateTime createTime,
                          LocalDateTime endTime, CompletionView completion, VerificationView verification,
                          DiagnosticsView diagnostics, List<ApprovalItem> approvals,
                          int files, int additions, int deletions) {
    }

    public record ChangeView(Long id, Long runId, String turnId, String filePath, String action,
                             String source, Integer additions, Integer deletions, String diffText,
                             String status, LocalDateTime createTime, String revertUnsupportedReason) {
    }

    public record Totals(int files, int additions, int deletions, int pending, int accepted, int reverted) {
    }

    public record ChangeSetView(Long sessionId, Long projectId, Long runFilter, String status,
                                String statusLabel, boolean accepted, VerificationView verification,
                                ApprovalSummary approvals, Totals totals, List<RunView> runs,
                                List<ChangeView> changes, String continuePrompt) {
    }

    public record Conflict(Long id, String filePath, String reason) {
    }

    public record RevertResult(boolean ok, int count, int failed, int skippedAccepted,
                               List<Conflict> conflicts) {
    }

    private static final class RunAggregate {
        private final AgentRun run;
        private String turnId;
        private String prompt;
        private CompletionView completion;
        private VerificationView verification;
        private DiagnosticsView diagnostics;
        private List<ApprovalItem> approvals = List.of();
        private int files;
        private int additions;
        private int deletions;

        private RunAggregate(AgentRun run) {
            this.run = run;
        }

        private RunView toView() {
            VerificationView effective = verification != null
                    ? verification : fromCompletion(completion, run.getId(), turnId);
            return new RunView(run.getId(), turnId, run.getState().name(), prompt,
                    run.getCreateTime(), run.getEndTime(), completion, effective, diagnostics,
                    approvals, files, additions, deletions);
        }
    }
}
