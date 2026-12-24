package com.capsule.agentkey.lsp;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * M1：本地 LSP 核心配置。
 *
 * <p>LSP 是可选增强：未检测到语言服务器、启动失败或超时都显式降级到
 * Java AST / 词边界文本 / 轻量索引，不阻塞 ReAct。语言服务器只使用内置
 * 受控目录、应用数据目录与设置页中用户显式填写的覆盖，不读取仓库内配置。</p>
 */
@Component
@ConfigurationProperties(prefix = "agent.lsp")
public class LspProperties {

    /** 总开关；关闭后不探测、不启动语言服务器 */
    private boolean enabled = true;

    /** 单次 JSON-RPC 请求超时（毫秒） */
    private long requestTimeoutMs = 10_000;

    /** 语言服务器 initialize 握手超时（毫秒）；冷启动首次索引可能较慢 */
    private long initializeTimeoutMs = 30_000;

    /** 同时常驻的语言服务器连接上限（按工作区 + 服务器隔离，超出按 LRU 关闭） */
    private int maxConnections = 4;

    /** 应用数据目录；留空默认 ${user.home}/.lunargold/lsp */
    private String dataDir = "";

    /** find_references 最多尝试多少个符号候选位置 */
    private int referenceCandidateLimit = 12;

    /** find_references 整次 LSP 查询超时（毫秒） */
    private long referenceTimeoutMs = 30_000;

    /** repo_map 最多对多少个文件调用 documentSymbol */
    private int repoMapMaxFiles = 40;

    /** repo_map 整次 LSP 符号查询超时（毫秒） */
    private long repoMapTimeoutMs = 15_000;

    /**
     * 语言服务器尚未就绪（初始化中）时的最大等待预算（毫秒）；超时立即降级到轻量索引/grep，
     * 初始化在后台继续完成，后续请求可直接复用。
     */
    private long startupWaitBudgetMs = 1500;

    /** 语言服务已有请求在途（忙碌）时是否快速降级；true 时不排队等待，直接降级并说明原因 */
    private boolean busyFastDegrade = true;

    /** 单个语言服务器常驻内存上限（MB）；0 表示关闭采样与重启策略 */
    private long memoryLimitMb = 512;

    /** 语言服务器内存采样间隔（毫秒），避免频繁调用平台命令 */
    private long memorySampleIntervalMs = 30_000;

    /** 显式指定 Node 可执行文件；留空优先内置 build/node-runtime，其次 PATH */
    private String nodeExecutable = "";

    /** 按需安装超时（毫秒） */
    private long installTimeoutMs = 300_000;

    /** npm registry 地址；固定官方源，不读取仓库配置（单测可覆盖为本地 HTTP 服务） */
    private String npmRegistry = "https://registry.npmjs.org";

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public long getRequestTimeoutMs() { return requestTimeoutMs; }
    public void setRequestTimeoutMs(long requestTimeoutMs) { this.requestTimeoutMs = requestTimeoutMs; }
    public long getInitializeTimeoutMs() { return initializeTimeoutMs; }
    public void setInitializeTimeoutMs(long initializeTimeoutMs) { this.initializeTimeoutMs = initializeTimeoutMs; }
    public int getMaxConnections() { return maxConnections; }
    public void setMaxConnections(int maxConnections) { this.maxConnections = maxConnections; }
    public String getDataDir() { return dataDir; }
    public void setDataDir(String dataDir) { this.dataDir = dataDir; }
    public int getReferenceCandidateLimit() { return referenceCandidateLimit; }
    public void setReferenceCandidateLimit(int referenceCandidateLimit) {
        this.referenceCandidateLimit = referenceCandidateLimit;
    }
    public long getReferenceTimeoutMs() { return referenceTimeoutMs; }
    public void setReferenceTimeoutMs(long referenceTimeoutMs) { this.referenceTimeoutMs = referenceTimeoutMs; }
    public int getRepoMapMaxFiles() { return repoMapMaxFiles; }
    public void setRepoMapMaxFiles(int repoMapMaxFiles) { this.repoMapMaxFiles = repoMapMaxFiles; }
    public long getRepoMapTimeoutMs() { return repoMapTimeoutMs; }
    public void setRepoMapTimeoutMs(long repoMapTimeoutMs) { this.repoMapTimeoutMs = repoMapTimeoutMs; }
    public long getStartupWaitBudgetMs() { return startupWaitBudgetMs; }
    public void setStartupWaitBudgetMs(long startupWaitBudgetMs) { this.startupWaitBudgetMs = startupWaitBudgetMs; }
    public boolean isBusyFastDegrade() { return busyFastDegrade; }
    public void setBusyFastDegrade(boolean busyFastDegrade) { this.busyFastDegrade = busyFastDegrade; }
    public long getMemoryLimitMb() { return memoryLimitMb; }
    public void setMemoryLimitMb(long memoryLimitMb) { this.memoryLimitMb = memoryLimitMb; }
    public long getMemorySampleIntervalMs() { return memorySampleIntervalMs; }
    public void setMemorySampleIntervalMs(long memorySampleIntervalMs) {
        this.memorySampleIntervalMs = memorySampleIntervalMs;
    }
    public String getNodeExecutable() { return nodeExecutable; }
    public void setNodeExecutable(String nodeExecutable) { this.nodeExecutable = nodeExecutable; }
    public long getInstallTimeoutMs() { return installTimeoutMs; }
    public void setInstallTimeoutMs(long installTimeoutMs) { this.installTimeoutMs = installTimeoutMs; }
    public String getNpmRegistry() { return npmRegistry; }
    public void setNpmRegistry(String npmRegistry) { this.npmRegistry = npmRegistry; }
}
