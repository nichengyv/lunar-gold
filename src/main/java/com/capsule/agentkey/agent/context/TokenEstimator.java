package com.capsule.agentkey.agent.context;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * R8c：上下文 token 估算。
 *
 * <p>不引入与模型绑定的 tokenizer：桌面端需要离线、确定性、可测试的近似值，
 * 用于同一会话内的相对比较与预算告警，不用于计费。
 *
 * <p>规则：CJK/全角字符按 1 token/字；其余字符按 3.5 字符/token 向上取整。
 * 这是中英混排下较保守的估计，宁可高估也不低估预算。
 */
public final class TokenEstimator {

    private static final double CHARS_PER_TOKEN = 3.5;

    private TokenEstimator() {
    }

    /** @return 估算 token；null/空串为 0 */
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        int other = 0;
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (isWide(codePoint)) {
                cjk++;
            } else {
                other++;
            }
            i += Character.charCount(codePoint);
        }
        int estimated = cjk + (int) Math.ceil(other / CHARS_PER_TOKEN);
        return Math.max(1, estimated);
    }

    /** 累加消息列表的 content；缺 content 的消息按 0 计 */
    public static int estimateMessages(List<ObjectNode> messages) {
        if (messages == null || messages.isEmpty()) {
            return 0;
        }
        int total = 0;
        for (ObjectNode message : messages) {
            total += estimate(message.path("content").asText(""));
        }
        return total;
    }

    /** CJK、日韩文字与全角标点；覆盖常见「一字一 token」区间 */
    private static boolean isWide(int codePoint) {
        return codePoint >= 0x2E80
                && (codePoint <= 0x9FFF
                || (codePoint >= 0xAC00 && codePoint <= 0xD7AF)
                || (codePoint >= 0xF900 && codePoint <= 0xFAFF)
                || (codePoint >= 0xFF00 && codePoint <= 0xFFEF)
                || (codePoint >= 0x20000 && codePoint <= 0x2FA1F));
    }
}
