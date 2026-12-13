package com.capsule.agentkey.service.onboarding;

/**
 * M6-04：单个文件的补丁，含原始内容、新内容与 diff。
 */
public record FilePatch(
        String file,
        String originalContent,
        String newContent,
        int additions,
        int deletions,
        String diff
) {
}
