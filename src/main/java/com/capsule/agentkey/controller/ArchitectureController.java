package com.capsule.agentkey.controller;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.config.RequiresCapability;
import com.capsule.agentkey.dto.ApiResponse;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.codegraph.MethodCallGraphService;
import com.capsule.agentkey.util.CurrentUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 代码链路查询：方法级调用图，按需从工作区代码确定性抽取，不落库、不缓存到磁盘。
 *
 * <p>文件变化后图自带新的版本指纹，前端只需按文件/方法重新拉取。</p>
 */
@RestController
@RequestMapping("/api/projects/{projectId}/architecture")
@RequiresCapability(Capability.LOCAL_WORKSPACE)
public class ArchitectureController {

    private final ProjectService projectService;
    private final MethodCallGraphService methodCallGraphService;

    public ArchitectureController(ProjectService projectService,
                                  MethodCallGraphService methodCallGraphService) {
        this.projectService = projectService;
        this.methodCallGraphService = methodCallGraphService;
    }

    /** 指定类的全部方法与出入度 */
    @GetMapping("/methods")
    public ApiResponse<MethodCallGraphService.TypeMethods> methods(@PathVariable Long projectId,
                                                                   @RequestParam String type) {
        return ApiResponse.success(methodCallGraphService.methods(requireWorkspaceRoot(projectId), type));
    }

    /** 以方法为中心的有界上下游调用子图 */
    @GetMapping("/trace")
    public ApiResponse<MethodCallGraphService.MethodTrace> trace(
            @PathVariable Long projectId,
            @RequestParam String method,
            @RequestParam(defaultValue = "both") String direction,
            @RequestParam(defaultValue = "4") int depth,
            @RequestParam(defaultValue = "200") int maxNodes) {
        return ApiResponse.success(methodCallGraphService.trace(
                requireWorkspaceRoot(projectId), method, direction, depth, maxNodes));
    }

    /** 可作为端到端链路起点的 controller 方法 */
    @GetMapping("/entries")
    public ApiResponse<MethodCallGraphService.EntryPoints> entries(
            @PathVariable Long projectId,
            @RequestParam(defaultValue = "300") int limit) {
        return ApiResponse.success(methodCallGraphService.entries(requireWorkspaceRoot(projectId), limit));
    }

    /** 端到端链路：从入口向下到 Repository/DB 边界的路径网 */
    @GetMapping("/chain")
    public ApiResponse<MethodCallGraphService.Chain> chain(
            @PathVariable Long projectId,
            @RequestParam String method,
            @RequestParam(defaultValue = "8") int depth,
            @RequestParam(defaultValue = "200") int maxNodes) {
        return ApiResponse.success(methodCallGraphService.chain(
                requireWorkspaceRoot(projectId), method, depth, maxNodes));
    }

    /**
     * 单个文件的链路：controller 类从所有入口展开，普通类从类方法展开；
     * 传入 method 时只展开该名字的方法（重载叠加）。
     */
    @GetMapping("/file-chain")
    public ApiResponse<MethodCallGraphService.FileChain> fileChain(
            @PathVariable Long projectId,
            @RequestParam String file,
            @RequestParam(required = false) String method,
            @RequestParam(defaultValue = "8") int depth,
            @RequestParam(defaultValue = "300") int maxNodes,
            @RequestParam(defaultValue = "8") int maxRoots) {
        return ApiResponse.success(methodCallGraphService.fileChain(
                requireWorkspaceRoot(projectId), file, method, depth, maxNodes, maxRoots));
    }

    private String requireWorkspaceRoot(Long projectId) {
        Project project = projectService.getOwned(CurrentUser.requireId(), projectId);
        if (project.getWorkspacePath() == null || project.getWorkspacePath().isBlank()) {
            throw new BusinessException("该项目尚未绑定工作区，请先选择文件夹");
        }
        return project.getWorkspacePath();
    }
}
