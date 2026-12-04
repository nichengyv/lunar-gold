package com.capsule.agentkey.agent.subtask;

/**
 * 子任务答案中的单条结构化事实（G3-01）。
 *
 * <p>由 {@link SubtaskRunCoordinator#parseFacts(String)} 从只读 child 答案末尾的
 * {@code FACTS:} 块确定性解析得到，不经过任何二次模型调用。父 Agent 只允许逐字引用
 * {@link #value()}，不得改写大小写、引号或字符顺序。
 *
 * @param name  常量名或事实名
 * @param value 文件中的原始字面值（保留引号，不做类型推断）
 * @param line  所在行号
 * @param path  相对工作区根的路径
 */
public record Fact(String name, String value, int line, String path) {
}
