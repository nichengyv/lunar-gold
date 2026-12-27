package com.capsule.agentkey.dto;

import lombok.Data;
import java.util.ArrayList;
import java.util.List;

@Data
public class ChatRequest {
    private String prompt;
    private Long sessionId;
    /**
     * 当前项目：会话列表按项目隔离；
     * 不传时后端回落到默认项目，已存在会话则以其自身归属为准。
     */
    private Long projectId;
    private List<Long> attachmentIds = new ArrayList<>();
    /** 对话模型；为空沿用会话已存配置，非法值回落到配置默认模型 */
    private String model;
    /**
     * 模型服务提供方（DEEPSEEK / OPENAI / SILICONFLOW / 自定义名称）。
     * 与 model 一起决定 Key 与 base-url；为空沿用会话已存值，再按已配置 Key 回落。
     */
    private String provider;
    /**
     * 推理强度：AUTO / LOW / MEDIUM / HIGH；为空按会话配置，再为空按 AUTO。
     * 这是用户唯一可见的推理控件，映射到模型原生参数；不决定工具轮次。
     */
    private String reasoningEffort;
    /** 工作权限：READ_ONLY / WRITE / EXECUTE；为空沿用会话配置，新会话继承项目默认 */
    private String permission;
    /** 客户端请求幂等键；同一用户重复提交时拒绝再次执行 */
    private String clientRequestId;
}