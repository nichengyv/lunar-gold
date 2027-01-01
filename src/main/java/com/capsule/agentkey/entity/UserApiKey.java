package com.capsule.agentkey.entity;

import jakarta.persistence.*;
import lombok.Data;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.time.LocalDateTime;

@Data
@Entity
@Table(name = "user_api_key", indexes = {
        @Index(name = "idx_user_provider", columnList = "userId,provider")//联合索引（要同时查这几个元素）
})
@EntityListeners(AuditingEntityListener.class)//生命周期监听器，开启自动时间填充
public class UserApiKey {
    @Id//主键
    @GeneratedValue(strategy = GenerationType.IDENTITY)//配置主键自动生成，strategy = GenerationType.IDENTITY指定生成策略为自增
    private Long id;

    @Column(nullable = false)//配置列名，nullable = false指定列名不为null
    private Long userId;

    @Column(nullable = false, length = 20)
    private String provider;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String encryptedKey;

    @Column(length = 50)
    private String keyAlias;

    /**
     * 自定义 OpenAI 兼容 base-url（含版本段，如 https://xxx/v1）。
     * 为空表示使用 ProviderCatalog 里的内置厂商地址；内置地址不落库，避免厂商换域名后旧数据失效。
     */
    @Column(length = 500)
    private String baseUrl;

    /**
     * 用户手填的自定义模型 ID（英文逗号拼接，由服务层归一化）；
     * 用于上游不提供 /models 的代理网关或私有部署。
     */
    @Column(columnDefinition = "TEXT")
    private String customModels;

    @CreatedDate//首次插入数据库时，自动填充创建时间，后续不再修改
    private LocalDateTime createTime;

    @LastModifiedDate//每次插入时填充，每次更新这条记录时，自动刷新为最新时间
    private LocalDateTime updateTime;
}
