package com.capsule.agentkey.entity;

import jakarta.persistence.*;
import lombok.Data;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

/**
 * 用户全局默认对话参数（设置页"对话默认"tab 的数据落库）。
 *
 * 每个用户一条记录（userId 唯一），存默认模型/推理强度/工作权限。
 * 新会话启动时用这个值初始化 chat store。
 *
 * 这里的推理强度是「用户可见的模型原生参数」（AUTO / LOW / MEDIUM / HIGH），
 * 不是内部执行预算；后者由服务端按档位自动推导，不接受用户直接指定。
 */
@Data
@Entity
@Table(name = "user_setting", uniqueConstraints = {
        @UniqueConstraint(name = "uk_us_user", columnNames = "userId")
})
@EntityListeners(AuditingEntityListener.class)
public class UserSetting {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long userId;

    /** 默认对话模型；为空表示未选择，由前端按可用列表自动挑选，禁止硬编码占位模型名 */
    @Column(length = 64)
    private String defaultModel = "";

    /** 默认对话模型所属 provider；为空按回落规则解析，避免多厂商时默认模型落到别的服务 */
    @Column(length = 32)
    private String defaultProvider;

    @Column(length = 20)
    private String defaultReasoningEffort = "AUTO";

    @Column(length = 16)
    private String defaultPermission = "MANUAL";

    /** 联网搜索开关（Tavily BYOK）；默认关闭，未配置 Key 时不可开启 */
    @Column(nullable = false)
    private Boolean webSearchEnabled = false;

    /** shell 模式的命令允许规则（换行/逗号分隔）；为空时使用内置默认列表 */
    @Column(columnDefinition = "TEXT")
    private String commandAllow;

    /** shell 模式的额外拒绝规则；内置拒绝项始终生效，不随这里清空 */
    @Column(columnDefinition = "TEXT")
    private String commandDeny;

    @CreatedDate
    @Column(updatable = false)
    private LocalDateTime createdAt;

    @LastModifiedDate
    private LocalDateTime updatedAt;
}
