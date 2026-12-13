package com.capsule.agentkey.service.selfknowledge;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 自我事实的离线校验器。
 *
 * <p>只校验结构和可静态确认的证据，不调用模型，也不启动应用。
 */
public final class SelfFactValidator {

    private static final Pattern LINE_RANGE = Pattern.compile("\\d+-\\d+");

    private SelfFactValidator() {
    }

    /**
     * 校验事实集合，返回所有问题描述；空列表表示通过。
     *
     * @param claims         事实集合
     * @param repositoryRoot 仓库根目录，用于校验证据路径是否存在
     */
    public static List<String> validate(List<SelfFactClaim> claims, Path repositoryRoot) {
        List<String> errors = new ArrayList<>();
        if (claims == null || claims.isEmpty()) {
            errors.add("self facts must not be empty");
            return errors;
        }

        Set<String> ids = new HashSet<>();
        for (SelfFactClaim claim : claims) {
            validateClaim(claim, repositoryRoot, ids, errors);
        }
        return errors;
    }

    private static void validateClaim(SelfFactClaim claim, Path repositoryRoot,
                                      Set<String> ids, List<String> errors) {
        if (claim == null) {
            errors.add("claim must not be null");
            return;
        }
        if (isBlank(claim.id())) {
            errors.add("claim id must not be blank");
        } else if (!ids.add(claim.id())) {
            errors.add("duplicate claim id: " + claim.id());
        }
        if (isBlank(claim.claim())) {
            errors.add("claim text must not be blank: " + claim.id());
        }
        if (claim.sourceKind() == null) {
            errors.add("claim sourceKind must not be null: " + claim.id());
        }
        if (claim.confidence() < 0.0 || claim.confidence() > 1.0) {
            errors.add("claim confidence must be between 0 and 1: " + claim.id());
        }
        if (isBlank(claim.verification())) {
            errors.add("claim verification must not be blank: " + claim.id());
        }

        SelfFactEvidence evidence = claim.evidence();
        if (evidence == null) {
            errors.add("claim evidence must not be null: " + claim.id());
            return;
        }
        if (claim.sourceKind() != null && evidence.kind() != claim.sourceKind()) {
            errors.add("claim sourceKind does not match evidence kind: " + claim.id());
        }
        if (!isBlank(evidence.path())) {
            Path resolved = repositoryRoot.resolve(evidence.path()).normalize();
            if (!Files.exists(resolved)) {
                errors.add("claim evidence path does not exist: " + claim.id() + " -> " + evidence.path());
            }
        }
        if (!isBlank(evidence.lineRange()) && !LINE_RANGE.matcher(evidence.lineRange()).matches()) {
            errors.add("claim evidence lineRange must be like 12-48: " + claim.id());
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
