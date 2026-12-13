package com.capsule.agentkey.service.selfknowledge;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 一条自我事实的证据定位。
 *
 * @param kind      证据来源类型
 * @param path      相对仓库根目录的源码、配置、脚本或文档路径
 * @param lineRange 可选行号范围，格式如 {@code 12-48}
 * @param revision  可选代码版本或文件指纹
 * @param command   运行事实对应的可复现命令或检查方式
 */
public record SelfFactEvidence(
        @JsonProperty("kind") SelfFactSourceKind kind,
        @JsonProperty("path") String path,
        @JsonProperty("lineRange") String lineRange,
        @JsonProperty("revision") String revision,
        @JsonProperty("command") String command
) {
}
