package com.capsule.agentkey.service.selfknowledge.extraction;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;

import java.util.List;

/**
 * 单文件事实抽取器。
 *
 * <p>每个抽取器只处理自己关心的文件类型或路径模式，返回该文件能直接支撑的事实。
 * 增量失效由 {@link SelfFactExtractor} 按文件哈希统一处理。
 */
public interface FileFactExtractor {

    /** 是否处理该相对路径。 */
    boolean supports(String relativePath);

    /**
     * 抽取事实。
     *
     * @param relativePath 相对仓库根目录的 POSIX 路径
     * @param content      文件文本内容
     * @param fileHash     文件内容哈希，用作证据 revision
     */
    List<SelfFactClaim> extract(String relativePath, String content, String fileHash);
}
