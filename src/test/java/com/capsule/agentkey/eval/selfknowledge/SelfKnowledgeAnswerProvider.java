package com.capsule.agentkey.eval.selfknowledge;

/**
 * 可插拔答案提供器。
 *
 * <p>M5-03 先支持脚本化答案；M5-04 再实现真实模型 provider，并将回答解析为
 * {@link SelfKnowledgeAnswer} 后交给同一个判定器。
 */
@FunctionalInterface
public interface SelfKnowledgeAnswerProvider {

    SelfKnowledgeAnswer answer(SelfKnowledgeQuestion question);
}
