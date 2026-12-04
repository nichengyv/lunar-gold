package com.capsule.agentkey.controller;

import com.capsule.agentkey.dto.ApiResponse;
import com.capsule.agentkey.entity.AgentRule;
import com.capsule.agentkey.entity.AgentRule.RuleScope;
import com.capsule.agentkey.repository.AgentRuleRepository;
import com.capsule.agentkey.service.AgentRulesFileService;
import com.capsule.agentkey.util.CurrentUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * Agent 规则 / Instruction CRUD（对标 Cursor .cursorrules + Trae @Rules）
 *
 * 三层 scope：
 *   GLOBAL  — 用户级（所有项目/会话生效），由后端 SecurityContext 自动取 userId，前端无需传；
 *             用户自建 GLOBAL 规则已迁移为全局规则文件（docs/agent-rules-files.md），这里保留回落
 *   PROJECT — 项目级（该项目所有会话生效），前端传 projectId
 *   SESSION — 会话级（仅当前会话生效），前端传 sessionId
 *
 * 内置规则已并入系统提示词（classpath:prompts/），不再有 builtin 种子，也不再提供开关 UI；
 * 全局规则改由 {@code rules/} 下多份 md 文件维护，本控制器只做文件读写代理。
 */
@RestController
@RequestMapping("/api/agent/rules")
@RequiredArgsConstructor
@Slf4j
public class AgentRuleController {

    private final AgentRuleRepository ruleRepo;
    private final AgentRulesFileService rulesFileService;
    private final com.capsule.agentkey.service.ProjectService projectService;

    /**
     * 拉规则列表。优先级：sessionId > projectId > 当前用户的全局规则。
     * 前端不拉全局规则时不传任何参数也能拿到当前用户的 GLOBAL 规则。
     */
    @GetMapping
    public ApiResponse<List<AgentRule>> list(
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) Long sessionId
    ) {
        if (sessionId != null) {
            return ApiResponse.success(ruleRepo.findBySessionIdAndScope(sessionId, RuleScope.SESSION));
        }
        if (projectId != null) {
            return ApiResponse.success(ruleRepo.findByProjectIdAndScope(projectId, RuleScope.PROJECT));
        }
        Long userId = CurrentUser.idOrNull();
        if (userId == null) {
            return ApiResponse.success(List.of());
        }
        return ApiResponse.success(ruleRepo.findByUserIdAndScope(userId, RuleScope.GLOBAL));
    }

    /** 构建 system prompt 时用：一次性拉齐三层 enabled 规则，按 GLOBAL→PROJECT→SESSION 排序 */
    @GetMapping("/effective")
    public ApiResponse<List<AgentRule>> effective(
            @RequestParam(required = false) Long userId,
            @RequestParam(required = false) Long projectId,
            @RequestParam(required = false) Long sessionId
    ) {
        return ApiResponse.success(ruleRepo.findEffectiveRules(userId, projectId, sessionId));
    }

    // ========== 全局规则文件（docs/agent-rules-files.md） ==========

    /** 列出 rules/ 下全部 md 文件（按文件名排序，注入顺序与之一致）；首次使用自动建模板 */
    @GetMapping("/global-files")
    public ApiResponse<List<AgentRulesFileService.RuleFile>> globalFiles() {
        return ApiResponse.success(rulesFileService.listGlobalFiles());
    }

    /** 新建或保存单份全局规则文件（临时文件 + 原子改名；下一轮对话注入时生效，无需重启） */
    @PutMapping("/global-files")
    public ApiResponse<AgentRulesFileService.RuleFile> saveGlobalFile(
            @RequestBody Map<String, String> body) {
        String name = body == null ? "" : body.getOrDefault("name", "");
        String content = body == null ? "" : body.getOrDefault("content", "");
        return ApiResponse.success(rulesFileService.writeGlobalFile(name, content));
    }

    /** 删除单份全局规则文件；删光后全局规则不再注入，UI 会提示 */
    @DeleteMapping("/global-files")
    public ApiResponse<Void> deleteGlobalFile(@RequestParam String name) {
        rulesFileService.deleteGlobalFile(name);
        return ApiResponse.success(null);
    }

    /**
     * 项目规则：工作区里全部可识别的规则文件（自有 .lunargold/rules、Cursor .cursor/rules 与
     * .cursorrules、AGENTS.md、CLAUDE.md、copilot-instructions），name 为工作区相对路径。
     */
    @GetMapping("/project-files")
    public ApiResponse<AgentRulesFileService.ProjectRulesState> projectFiles(@RequestParam Long projectId) {
        return ApiResponse.success(
                rulesFileService.readProjectRules(workspaceOf(projectId)));
    }

    /** 新建或保存单份项目规则文件（path 为工作区相对路径；只允许受支持的规则位置） */
    @PutMapping("/project-files")
    public ApiResponse<AgentRulesFileService.RuleFile> saveProjectFile(
            @RequestBody Map<String, Object> body) {
        Long projectId = requireProjectId(body);
        Object rawPath = body.get("path");
        Object rawContent = body.get("content");
        return ApiResponse.success(rulesFileService.writeProjectFile(
                workspaceOf(projectId),
                rawPath instanceof String path ? path : "",
                rawContent instanceof String content ? content : ""));
    }

    /** 删除单份项目规则文件 */
    @DeleteMapping("/project-files")
    public ApiResponse<Void> deleteProjectFile(@RequestParam Long projectId, @RequestParam String path) {
        rulesFileService.deleteProjectFile(workspaceOf(projectId), path);
        return ApiResponse.success(null);
    }

    private Long requireProjectId(Map<String, Object> body) {
        Object rawId = body == null ? null : body.get("projectId");
        if (!(rawId instanceof Number projectId)) {
            throw new com.capsule.agentkey.exception.BusinessException(
                    com.capsule.agentkey.exception.ErrorCode.PARAM_INVALID, "缺少 projectId");
        }
        return projectId.longValue();
    }

    /** 项目归属校验：只能查看自己的工作区 */
    private String workspaceOf(Long projectId) {
        com.capsule.agentkey.entity.Project project =
                projectService.getOwned(CurrentUser.requireId(), projectId);
        return project.getWorkspacePath();
    }

    /** 新建规则。scope 由哪一个 id 非空自动推断；全局规则自动注入当前用户 */
    @PostMapping
    @Transactional
    public ApiResponse<AgentRule> create(@RequestBody AgentRule rule) {
        if (rule.getScope() == null) {
            if (rule.getSessionId() != null) rule.setScope(RuleScope.SESSION);
            else if (rule.getProjectId() != null) rule.setScope(RuleScope.PROJECT);
            else {
                // 全局规则：自动绑定当前登录用户
                rule.setScope(RuleScope.GLOBAL);
                rule.setUserId(CurrentUser.idOrNull());
            }
        }
        rule.setBuiltin(false);
        rule.setEnabled(true);
        return ApiResponse.success(ruleRepo.save(rule));
    }

    /** 改规则内容 / enabled 开关 */
    @PutMapping("/{id}")
    @Transactional
    public ResponseEntity<ApiResponse<AgentRule>> update(@PathVariable Long id, @RequestBody AgentRule patch) {
        return ruleRepo.findById(id).map(r -> {
            if (patch.getName() != null) r.setName(patch.getName());
            if (patch.getDescription() != null) r.setDescription(patch.getDescription());
            if (patch.getContent() != null) r.setContent(patch.getContent());
            r.setEnabled(patch.isEnabled());
            return ResponseEntity.ok(ApiResponse.success(ruleRepo.save(r)));
        }).orElse(ResponseEntity.notFound().build());
    }

    /** 切开关（单独一个 endpoint 给前端 toggle 调用，避免传整个 body） */
    @PatchMapping("/{id}/toggle")
    @Transactional
    public ResponseEntity<ApiResponse<Map<String, Object>>> toggle(
            @PathVariable Long id, @RequestBody Map<String, Boolean> body) {
        boolean enabled = body.getOrDefault("enabled", true);
        return ruleRepo.findById(id).<ResponseEntity<ApiResponse<Map<String, Object>>>>map(r -> {
            r.setEnabled(enabled);
            ruleRepo.save(r);
            return ResponseEntity.ok(ApiResponse.success(Map.of("id", id, "enabled", enabled)));
        }).orElse(ResponseEntity.notFound().build());
    }

    /** 删除规则 */
    @DeleteMapping("/{id}")
    @Transactional
    public ResponseEntity<ApiResponse<Void>> delete(@PathVariable Long id) {
        return ruleRepo.findById(id).map(r -> {
            ruleRepo.delete(r);
            return ResponseEntity.ok(ApiResponse.<Void>success(null));
        }).orElse(ResponseEntity.notFound().build());
    }
}
