package com.capsule.agentkey.entity;

import jakarta.persistence.*;
import lombok.Data;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "chat_session", indexes = {
        @Index(name = "idx_user_id", columnList = "userId")
})
@EntityListeners(AuditingEntityListener.class)
public class ChatSession {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    /** 所属项目：会话列表按项目过滤 */
    @Column(nullable = false)
    private Long projectId;

    @Column(length = 100)
    private String title;

    /** 较早对话的滚动压缩摘要：历史超预算时生成，后续每轮注入 system prompt */
    @Column(columnDefinition = "TEXT")
    private String contextSummary;

    /** 已压缩到的最后一条 chat_message.id，增量压缩游标，避免每轮重复压缩同一段历史 */
    private Long summaryUntilId;

    /** 会话使用的对话模型；为空按配置默认模型处理 */
    @Column(length = 60)
    private String model;

    /**
     * 会话使用的模型服务提供方；为空按用户已配置 Key 回落。
     * 与 model 一起决定请求打到哪家 base-url、用哪把 Key。
     */
    @Column(length = 32)
    private String provider;

    /** 内部执行档位：FAST / STANDARD / DEEP；为空按 STANDARD 处理。只决定轮次与上下文预算，不代表模型原生推理强度 */
    @Column(length = 20)
    private String executionProfile;

    /**
     * 用户选择的推理强度：AUTO / LOW / MEDIUM / HIGH；为空按 AUTO 处理。
     * 与 executionProfile 相互独立：前者表达「请求模型想多深」，后者是服务端自动管理的执行预算。
     */
    @Column(length = 20)
    private String reasoningEffort;

    /** 工作权限：READ_ONLY / WRITE / EXECUTE；为空按 EXECUTE 处理 */
    @Column(length = 20)
    private String permission;

    /**
     * R8d：任务态清除游标。id <= 该值的历史 Run 不再参与任务态投影；
     * 只影响投影，不删除计划与事件，之后的新 Run 自然恢复跟踪。
     */
    private Long taskStateClearedRunId;

    @CreatedDate
    private LocalDateTime createTime;

    @LastModifiedDate
    private LocalDateTime updateTime;
}
