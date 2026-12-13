package com.capsule.agentkey.service.selfknowledge.extraction;

import com.capsule.agentkey.service.selfknowledge.SelfFactClaim;
import com.capsule.agentkey.service.selfknowledge.SelfFactEvidence;
import com.capsule.agentkey.service.selfknowledge.SelfFactSourceKind;

/**
 * 构造带证据的代码事实。
 */
final class FactClaimFactory {

    private FactClaimFactory() {
    }

    static SelfFactClaim codeFact(String id, String claim, String relativePath, int line, String fileHash) {
        String lineRange = line <= 0 ? null : line + "-" + line;
        return new SelfFactClaim(
                id,
                claim,
                SelfFactSourceKind.CODE,
                new SelfFactEvidence(SelfFactSourceKind.CODE, relativePath, lineRange, fileHash, null),
                "static",
                0.9
        );
    }
}
