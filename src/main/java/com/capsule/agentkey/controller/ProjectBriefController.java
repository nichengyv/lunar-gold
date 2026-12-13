package com.capsule.agentkey.controller;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.config.RequiresCapability;
import com.capsule.agentkey.dto.ApiResponse;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.brief.ProjectBriefService;
import com.capsule.agentkey.util.CurrentUser;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 资源管理器里的定向简报：
 * 1. 输入工作区文件/目录或网页 URL，生成一张 Markdown 简报卡片；
 * 2. 在卡片内追问技术细节。
 *
 * <p>卡片状态只存在后端内存，按用户 + 项目隔离，不写入任何项目会话表。
 */
@RestController
@RequestMapping("/api/projects/{projectId}/brief")
@RequiresCapability(Capability.LOCAL_WORKSPACE)
public class ProjectBriefController {

    private final ProjectService projectService;
    private final ProjectBriefService projectBriefService;

    public ProjectBriefController(ProjectService projectService,
                                  ProjectBriefService projectBriefService) {
        this.projectService = projectService;
        this.projectBriefService = projectBriefService;
    }

    /** 生成简报卡片 */
    @PostMapping
    public ApiResponse<ProjectBriefService.BriefCard> create(@PathVariable Long projectId,
                                                             @RequestBody CreateRequest request) {
        Long userId = CurrentUser.requireId();
        Project project = projectService.getOwned(userId, projectId);
        return ApiResponse.success(projectBriefService.create(
                userId, projectId, project.getWorkspacePath(),
                request == null ? null : request.target(),
                request == null ? null : request.model(),
                request == null ? null : request.provider()));
    }

    /** 在卡片内追问 */
    @PostMapping("/{cardId}/ask")
    public ApiResponse<ProjectBriefService.BriefAnswer> ask(@PathVariable Long projectId,
                                                            @PathVariable String cardId,
                                                            @RequestBody AskRequest request) {
        Long userId = CurrentUser.requireId();
        projectService.getOwned(userId, projectId);
        return ApiResponse.success(projectBriefService.ask(
                userId, projectId, cardId, request == null ? null : request.question()));
    }

    /** 关闭卡片时释放内存状态 */
    @DeleteMapping("/{cardId}")
    public ApiResponse<Void> release(@PathVariable Long projectId, @PathVariable String cardId) {
        Long userId = CurrentUser.requireId();
        projectService.getOwned(userId, projectId);
        projectBriefService.release(userId, projectId, cardId);
        return ApiResponse.success(null);
    }

    public record CreateRequest(String target, String model, String provider) {}

    public record AskRequest(String question) {}
}
