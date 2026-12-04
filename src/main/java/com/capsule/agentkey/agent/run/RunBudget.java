package com.capsule.agentkey.agent.run;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 父子 Run 共享的预算（R7c）。
 *
 * <p>子智能体不能通过新建 Run 重置父 Run 的 token / 时间预算：同一次委派里，
 * 父与所有子 Run 累计到同一个实例。各 Run 仍然分别记录自己的 usage，
 * 便于审计与父 Run 收尾时的用量汇总。
 */
public final class RunBudget {

    private final long maxTokens;
    private final long maxSeconds;
    private final long startedAtMillis;
    private final AtomicLong usedTokens;

    /**
     * G2-01：父 Run 的委派专项配额与切片计数。
     *
     * <p>只做成本切片的观测与准入判断，不建立第二套共享账本：child 的真实 token
     * 仍由 {@link #addTokens(long)} 唯一扣减，这里只累加“属于委派的那部分”。
     */
    private volatile long delegationMaxTokens;
    private volatile long delegationMaxSeconds;
    private final AtomicLong delegationUsedTokens = new AtomicLong();
    /** 首次委派的时间戳；0 表示尚未发生委派 */
    private final AtomicLong delegationStartedAt = new AtomicLong();
    /** DELEGATED / REJECTED_BUDGET / REJECTED_POLICY / null（未发生委派） */
    private volatile String delegationAdmission;

    /**
     * @param maxTokens  总 token 预算；<=0 表示回退到调用方的本地限制
     * @param maxSeconds 总时长预算（秒）；<=0 表示不限时
     */
    public RunBudget(long maxTokens, long maxSeconds) {
        this(maxTokens, maxSeconds, 0, 0);
    }

    /**
     * 从断点继续共享预算。
     *
     * @param usedTokens 恢复前父 Run 自身与所有子 Run 已消耗的 token
     * @param elapsedMs 已执行时长，不包含进程停止到用户续跑之间的停机时间
     */
    public RunBudget(long maxTokens, long maxSeconds, long usedTokens, long elapsedMs) {
        this.maxTokens = maxTokens;
        this.maxSeconds = maxSeconds;
        this.usedTokens = new AtomicLong(Math.max(0, usedTokens));
        this.startedAtMillis = System.currentTimeMillis() - Math.max(0, elapsedMs);
    }

    public void addTokens(long tokens) {
        if (tokens > 0) {
            usedTokens.addAndGet(tokens);
        }
    }

    public long usedTokens() {
        return usedTokens.get();
    }

    /**
     * 剩余 token 预算。
     *
     * <p>本实例没有总预算时回退到 {@code fallbackMax}；两者都不限制时返回 0
     * （{@code StreamPublisher} 把 <=0 视为不限）。
     */
    public long remainingTokens(long fallbackMax) {
        long max = maxTokens > 0 ? maxTokens : fallbackMax;
        if (max <= 0) {
            return 0;
        }
        return Math.max(1, max - usedTokens.get());
    }

    public boolean timeExceeded() {
        return maxSeconds > 0
                && System.currentTimeMillis() - startedAtMillis >= maxSeconds * 1000L;
    }

    public long elapsedMillis() {
        return System.currentTimeMillis() - startedAtMillis;
    }

    // ------------------------------------------------------------------
    // G2-01：委派专项预算
    // ------------------------------------------------------------------

    /**
     * 配置委派专项配额；两种构造路径（新 Run / 断点续跑）都可调用，
     * 避免为“恢复已用委派 token”再增加一套构造重载。
     *
     * @param maxTokens  委派累计 token 上限；<=0 不额外限制
     * @param maxSeconds 从首次委派起算的时长上限（秒）；<=0 不额外限制
     */
    public synchronized void configureDelegation(long maxTokens, long maxSeconds) {
        this.delegationMaxTokens = maxTokens;
        this.delegationMaxSeconds = maxSeconds;
    }

    /** 续跑时把已持久化的 child 用量播种进委派切片，避免配额被整份重置 */
    public void seedDelegationTokens(long tokens) {
        if (tokens > 0) {
            delegationUsedTokens.addAndGet(tokens);
        }
    }

    /** 是否还能启动新的委派：token 与时长都未超额；未配置配额时恒为 true */
    public boolean delegationAllowed() {
        if (delegationMaxTokens > 0 && delegationUsedTokens.get() >= delegationMaxTokens) {
            return false;
        }
        return !(delegationMaxSeconds > 0 && delegationElapsedMillis() >= delegationMaxSeconds * 1000L);
    }

    /** 记录首次委派起点；重复调用不重置起点，保证时长按整次委派累计 */
    public void beginDelegation() {
        delegationStartedAt.compareAndSet(0L, System.currentTimeMillis());
        if (delegationAdmission == null) {
            delegationAdmission = "DELEGATED";
        }
    }

    /** 累加本次委派消耗的 child token；不扣 usedTokens（child 已实时扣减共享预算） */
    public void addDelegationTokens(long tokens) {
        if (tokens > 0) {
            delegationUsedTokens.addAndGet(tokens);
        }
    }

    /** 记录委派被拒绝的类别：BUDGET（专项配额耗尽）/ POLICY（提权、过多、解析失败） */
    public void markDelegationRejected(String reason) {
        if ("BUDGET".equals(reason)) {
            delegationAdmission = "REJECTED_BUDGET";
        } else {
            delegationAdmission = "REJECTED_POLICY";
        }
    }

    public long delegationUsedTokens() {
        return delegationUsedTokens.get();
    }

    public String delegationAdmission() {
        return delegationAdmission;
    }

    /** 从首次委派起算的毫秒数；尚未委派时为 0 */
    public long delegationElapsedMillis() {
        long started = delegationStartedAt.get();
        return started == 0 ? 0 : System.currentTimeMillis() - started;
    }
}
