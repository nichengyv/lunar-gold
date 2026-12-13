package com.capsule.agentkey.eval.selfknowledge;

import java.util.List;

/**
 * 答案提供器返回的结构化回答。
 *
 * <p>{@code evidence} 是回答中实际引用的证据路径；真实模型接入时也应要求模型输出同样结构，
 * 避免只靠自然语言猜测证据归属。
 */
public record SelfKnowledgeAnswer(
        String text,
        List<String> evidence
) {
}
