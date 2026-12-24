package com.capsule.agentkey.lsp;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * M3 Phase 2：语言服务器进程常驻内存采样（best-effort，不阻塞主链路）。
 *
 * <p>默认实现按平台读取进程 RSS：Linux /proc、macOS ps、Windows tasklist。
 * 采样失败或平台不支持时返回空，调用方按"未知"处理，不据此重启连接。</p>
 */
@FunctionalInterface
public interface LspMemoryProbe {

    /** 返回进程常驻内存字节数；无法获取时返回 empty */
    OptionalLong residentBytes(long pid);

    LspMemoryProbe SYSTEM = LspMemoryProbe::sampleSystemProcess;

    private static OptionalLong sampleSystemProcess(long pid) {
        if (pid <= 0) {
            return OptionalLong.empty();
        }
        try {
            String os = System.getProperty("os.name", "").toLowerCase();
            if (os.contains("linux")) {
                return readLinuxProcRss(pid);
            }
            if (os.contains("mac") || os.contains("darwin")) {
                return runAndParse(List.of("ps", "-o", "rss=", "-p", String.valueOf(pid)),
                        LspMemoryProbe::parseKb);
            }
            if (os.contains("win")) {
                return runAndParse(List.of("tasklist", "/FI", "PID eq " + pid, "/FO", "CSV", "/NH"),
                        LspMemoryProbe::parseTasklistCsvKb);
            }
        } catch (Exception ignored) {
            // 采样失败不影响主链路
        }
        return OptionalLong.empty();
    }

    private static OptionalLong readLinuxProcRss(long pid) {
        try {
            Path status = Path.of("/proc", String.valueOf(pid), "status");
            for (String line : Files.readAllLines(status, StandardCharsets.UTF_8)) {
                if (line.startsWith("VmRSS:")) {
                    String[] parts = line.trim().split("\\s+");
                    if (parts.length >= 2) {
                        return OptionalLong.of(Long.parseLong(parts[1]) * 1024L);
                    }
                }
            }
        } catch (Exception ignored) {
            // /proc 不可读时按未知处理
        }
        return OptionalLong.empty();
    }

    private static OptionalLong runAndParse(List<String> command, java.util.function.Function<String, Long> parser) {
        Process process = null;
        try {
            process = new ProcessBuilder(command).redirectErrorStream(true).start();
            if (!process.waitFor(1500, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly();
                return OptionalLong.empty();
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            Long kb = parser.apply(output);
            return kb == null ? OptionalLong.empty() : OptionalLong.of(kb * 1024L);
        } catch (Exception ignored) {
            return OptionalLong.empty();
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    private static Long parseKb(String output) {
        String trimmed = output.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        String token = trimmed.split("\\s+")[0];
        try {
            return Long.parseLong(token);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Long parseTasklistCsvKb(String output) {
        Pattern pattern = Pattern.compile("\"(\\d[\\d,.]*)\\s*K\"\\s*$");
        for (String line : output.split("\\R")) {
            Matcher matcher = pattern.matcher(line.trim());
            if (matcher.find()) {
                try {
                    String digits = matcher.group(1).replace(",", "").replace(".", "");
                    return Long.parseLong(digits);
                } catch (NumberFormatException ignored) {
                    // 尝试下一行
                }
            }
        }
        return null;
    }
}
