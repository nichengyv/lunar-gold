package com.capsule.agentkey.service.sandbox;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 命令沙箱的对外文案。
 *
 * <p>金月不做 OS 级文件隔离（不要求工作区归属，也不需要 takeown 修 ACL）：
 * 命令以当前用户身份执行，靠 {@link ProcessSandbox}（Windows Job Object）回收进程树
 * 并限制单进程内存与 Job 内进程数；写入边界由审批与允许列表决定。
 * 文案必须如实描述这一点，不能让用户或模型误以为存在文件隔离。</p>
 */
@Component
@Slf4j
public class SandboxSettings {

    /** 审批卡片 note 的附加说明 */
    public String commandNote() {
        return "沙箱：进程级防护（Job Object，无文件隔离）";
    }

    /** 工具描述里的补充说明 */
    public String toolHint() {
        return "\n8. 沙箱：进程级防护（Job Object 回收进程树并限内存/进程数），不做文件隔离；"
                + "写入边界由审批与允许列表决定";
    }

    /** 启动日志 / 诊断用的一句话 */
    public String describe() {
        return "进程级防护（Job Object：进程树回收 + 内存/进程数限额），不做文件隔离";
    }

    @PostConstruct
    void logStartup() {
        log.info("命令沙箱: {}", describe());
    }
}
