package com.capsule.agentkey.service;

import com.capsule.agentkey.entity.AgentRule;
import com.capsule.agentkey.entity.AgentRule.RuleScope;
import com.capsule.agentkey.exception.BusinessException;
import com.capsule.agentkey.repository.AgentRuleRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Agent 规则文件服务：全局规则多文件读写、注入拼接、项目来源发现、DB 规则迁移
 * （docs/agent-rules-files.md）。
 */
class AgentRulesFileServiceTest {

    @TempDir
    Path dataDir;

    private AgentRuleRepository ruleRepo;
    private AgentRulesFileService service;

    @BeforeEach
    void setUp() {
        ruleRepo = mock(AgentRuleRepository.class);
        service = new AgentRulesFileService(dataDir.toString(), ruleRepo);
    }

    private AgentRule rule(long id, String name, String content, boolean enabled) {
        AgentRule r = new AgentRule();
        r.setId(id);
        r.setName(name);
        r.setContent(content);
        r.setScope(RuleScope.GLOBAL);
        r.setEnabled(enabled);
        r.setBuiltin(false);
        return r;
    }

    // ========== 全局规则文件（多文件目录） ==========

    @Test
    void 首次列出时自动创建global模板() {
        List<AgentRulesFileService.RuleFile> files = service.listGlobalFiles();

        assertEquals(1, files.size());
        AgentRulesFileService.RuleFile file = files.get(0);
        assertEquals("global.md", file.name());
        assertFalse(file.content().isBlank(), "模板要有说明文字");
        assertTrue(Files.isRegularFile(Path.of(file.path())), "模板要真实落盘");
        assertTrue(file.path().endsWith("rules" + java.io.File.separator + "global.md"), file.path());
    }

    @Test
    void 保存后可列出并读回内容() {
        service.writeGlobalFile("style.md", "- 回答用中文");

        List<AgentRulesFileService.RuleFile> files = service.listGlobalFiles();
        assertEquals(List.of("style.md"), files.stream().map(AgentRulesFileService.RuleFile::name).toList());
        assertEquals("- 回答用中文", files.get(0).content());
        assertEquals(7, files.get(0).chars());
        assertEquals("- 回答用中文", service.readGlobalFile("style.md").content());
    }

    @Test
    void 注入按文件名排序拼接() {
        service.writeGlobalFile("b.md", "B 规则");
        service.writeGlobalFile("a.md", "A 规则");

        assertEquals("A 规则\n\nB 规则", service.readGlobalQuietly());
    }

    @Test
    void 注入总量超过上限时截断并标注() {
        char[] big = new char[AgentRulesFileService.MAX_INJECT_CHARS + 5_000];
        java.util.Arrays.fill(big, 'a');
        service.writeGlobalFile("big.md", new String(big));

        String injected = service.readGlobalQuietly();

        assertTrue(injected.startsWith("a".repeat(100)), injected.substring(0, 10));
        assertTrue(injected.length() > AgentRulesFileService.MAX_INJECT_CHARS);
        assertTrue(injected.contains("已截断"), "截断要在末尾显式标注");
    }

    @Test
    void 非法文件名一律拒绝() {
        assertThrows(BusinessException.class, () -> service.writeGlobalFile("../evil.md", "x"));
        assertThrows(BusinessException.class, () -> service.writeGlobalFile("sub/a.md", "x"));
        assertThrows(BusinessException.class, () -> service.writeGlobalFile("a.txt", "x"));
        assertThrows(BusinessException.class, () -> service.writeGlobalFile("", "x"));
        assertThrows(BusinessException.class, () -> service.writeGlobalFile(null, "x"));
        assertThrows(BusinessException.class, () -> service.readGlobalFile("  "));
    }

    @Test
    void 读取不存在的文件报参数错误() {
        assertThrows(BusinessException.class, () -> service.readGlobalFile("missing.md"));
    }

    @Test
    void 单文件超过256KB拒绝保存() {
        char[] big = new char[AgentRulesFileService.MAX_FILE_BYTES + 1];
        java.util.Arrays.fill(big, 'a');

        assertThrows(BusinessException.class, () -> service.writeGlobalFile("big.md", new String(big)));
    }

    @Test
    void 删光文件后不再自动建模板() {
        service.listGlobalFiles(); // 首次使用建 global.md
        service.deleteGlobalFile("global.md");

        assertTrue(service.listGlobalFiles().isEmpty(), "用户主动删光就保持为空，全局规则不生效");
        assertFalse(Files.exists(service.globalFile()), "不能偷偷重建模板");
        assertEquals("", service.readGlobalQuietly());
    }

    @Test
    void 删除不存在的文件报参数错误() {
        assertThrows(BusinessException.class, () -> service.deleteGlobalFile("none.md"));
    }

    @Test
    void 注入侧读取失败降级为空串() {
        // dataDir 指向一个普通文件 → rules 目录无法创建 → 读取必然失败
        try {
            Path fake = dataDir.resolve("not-a-dir");
            Files.writeString(fake, "x");
            AgentRulesFileService broken = new AgentRulesFileService(fake.toString(), ruleRepo);

            assertEquals("", broken.readGlobalQuietly(), "任何异常都降级为空，不阻断推理");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ========== 项目规则文件（兼容 Cursor / AGENTS / Copilot 等已有格式） ==========

    @Test
    void 项目规则发现全部支持的来源() throws Exception {
        Path workspace = Files.createDirectories(dataDir.resolve("ws"));
        Path own = Files.createDirectories(workspace.resolve(".lunargold/rules"));
        Files.writeString(own.resolve("b.md"), "B 规则", StandardCharsets.UTF_8);
        Files.writeString(own.resolve("a.md"), "A 规则", StandardCharsets.UTF_8);
        Files.writeString(workspace.resolve("AGENTS.md"), "仓库约定", StandardCharsets.UTF_8);
        Path cursor = Files.createDirectories(workspace.resolve(".cursor/rules"));
        Files.writeString(cursor.resolve("style.mdc"), "Cursor 规则", StandardCharsets.UTF_8);

        AgentRulesFileService.ProjectRulesState state = service.readProjectRules(workspace.toString());

        assertEquals(List.of(".lunargold/rules/a.md", ".lunargold/rules/b.md",
                        ".cursor/rules/style.mdc", "AGENTS.md"),
                state.files().stream().map(AgentRulesFileService.RuleFile::name).toList());
        assertEquals("A 规则", state.files().get(0).content());
    }

    @Test
    void 项目规则只有AGENTS时也能列出() throws Exception {
        Path workspace = Files.createDirectories(dataDir.resolve("ws-agents"));
        Files.writeString(workspace.resolve("AGENTS.md"), "旧约定", StandardCharsets.UTF_8);

        AgentRulesFileService.ProjectRulesState state = service.readProjectRules(workspace.toString());

        assertEquals(1, state.files().size());
        assertEquals("AGENTS.md", state.files().get(0).name());
        assertEquals("旧约定", state.files().get(0).content());
    }

    @Test
    void 项目规则新建与删除() throws Exception {
        Path workspace = Files.createDirectories(dataDir.resolve("ws-write"));

        AgentRulesFileService.RuleFile saved = service.writeProjectFile(
                workspace.toString(), ".lunargold/rules/style.md", "构建用 mvn -q compile");
        assertEquals("构建用 mvn -q compile", saved.content());
        assertEquals(".lunargold/rules/style.md", saved.name());
        assertTrue(Files.isRegularFile(workspace.resolve(".lunargold/rules/style.md")));

        service.deleteProjectFile(workspace.toString(), ".lunargold/rules/style.md");
        assertFalse(Files.exists(workspace.resolve(".lunargold/rules/style.md")));
        assertTrue(service.readProjectRules(workspace.toString()).files().isEmpty());
    }

    @Test
    void 可直接编辑用户已有的AGENTS与Cursor规则() throws Exception {
        Path workspace = Files.createDirectories(dataDir.resolve("ws-existing"));
        Files.writeString(workspace.resolve("AGENTS.md"), "旧约定", StandardCharsets.UTF_8);
        Path cursor = Files.createDirectories(workspace.resolve(".cursor/rules"));
        Files.writeString(cursor.resolve("style.mdc"), "旧 Cursor 规则", StandardCharsets.UTF_8);

        service.writeProjectFile(workspace.toString(), "AGENTS.md", "新的仓库约定");
        service.writeProjectFile(workspace.toString(), ".cursor/rules/style.mdc", "新的 Cursor 规则");

        assertEquals("新的仓库约定", Files.readString(workspace.resolve("AGENTS.md"), StandardCharsets.UTF_8));
        assertEquals("新的 Cursor 规则",
                Files.readString(cursor.resolve("style.mdc"), StandardCharsets.UTF_8));
    }

    @Test
    void 非规则路径与工作区未绑定时拒绝() throws Exception {
        Path workspace = Files.createDirectories(dataDir.resolve("ws-invalid"));

        assertThrows(BusinessException.class,
                () -> service.writeProjectFile(workspace.toString(), "../evil.md", "x"));
        assertThrows(BusinessException.class,
                () -> service.writeProjectFile(workspace.toString(), "src/App.java", "x"));
        assertThrows(BusinessException.class,
                () -> service.writeProjectFile(workspace.toString(), ".lunargold/rules/a.txt", "x"));
        assertThrows(BusinessException.class,
                () -> service.writeProjectFile(workspace.toString(), "AGENTS.txt", "x"));
        assertThrows(BusinessException.class,
                () -> service.writeProjectFile("  ", ".lunargold/rules/a.md", "x"));
        assertThrows(BusinessException.class, () -> service.readProjectRules(null));
        assertThrows(BusinessException.class, () -> service.readProjectRules("  "));
        assertThrows(BusinessException.class,
                () -> service.readProjectRules(dataDir.resolve("no-such-ws").toString()));
        assertThrows(BusinessException.class,
                () -> service.deleteProjectFile(workspace.toString(), ".lunargold/rules/none.md"));
    }

    @Test
    void 项目规则单文件超过256KB拒绝保存() throws Exception {
        Path workspace = Files.createDirectories(dataDir.resolve("ws-big"));
        char[] big = new char[AgentRulesFileService.MAX_FILE_BYTES + 1];
        java.util.Arrays.fill(big, 'a');

        assertThrows(BusinessException.class,
                () -> service.writeProjectFile(workspace.toString(), ".lunargold/rules/big.md", new String(big)));
    }

    // ========== GLOBAL 迁移（启动时一次性） ==========

    @Test
    void 启动迁移导出规则并标记migrated() {
        AgentRule enabled = rule(1, "中文回答", "回答使用中文", true);
        AgentRule disabled = rule(2, "停用的规则", "这条在应用内是停用状态", false);
        when(ruleRepo.findByScopeAndBuiltin(RuleScope.GLOBAL, false))
                .thenReturn(List.of(enabled, disabled));

        int migrated = service.migrateGlobalIfNeeded();

        assertEquals(2, migrated);
        String file = service.readGlobalFile("global.md").content();
        assertTrue(file.contains("回答使用中文"), "启用规则导出为正文");
        assertTrue(file.contains("## 中文回答"), "启用规则带标题");
        assertTrue(file.contains("（未启用）"), "停用规则进归档区，避免迁移即激活");
        assertTrue(file.contains("这条在应用内是停用状态"), "停用规则内容保留不丢");
        assertTrue(enabled.isMigrated(), "导出成功才标记");
        assertTrue(disabled.isMigrated());
        verify(ruleRepo).save(enabled);
        verify(ruleRepo).save(disabled);
    }

    @Test
    void 已迁移的规则下次启动不再重复追加() {
        AgentRule r = rule(1, "中文回答", "回答使用中文", true);
        when(ruleRepo.findByScopeAndBuiltin(RuleScope.GLOBAL, false)).thenReturn(List.of(r));

        service.migrateGlobalIfNeeded();
        // 标记失败后重试的场景：文件里已有该规则，靠 containsRule 去重
        r.setMigrated(false);
        service.migrateGlobalIfNeeded();

        String file = service.readGlobalFile("global.md").content();
        assertEquals(1, file.split("回答使用中文", -1).length - 1, "同一规则正文只出现一次");
    }

    @Test
    void 没有未迁移规则时不做任何IO() {
        when(ruleRepo.findByScopeAndBuiltin(RuleScope.GLOBAL, false)).thenReturn(List.of());

        assertEquals(0, service.migrateGlobalIfNeeded());
        assertFalse(Files.exists(dataDir.resolve("rules")), "不该创建 rules 目录");
    }

    @Test
    void 导出失败不标记migrated() throws Exception {
        // dataDir 是普通文件 → 写 rules/global.md 必然失败
        Path fake = dataDir.resolve("file-as-dir");
        Files.writeString(fake, "x");
        AgentRulesFileService broken = new AgentRulesFileService(fake.toString(), ruleRepo);
        AgentRule r = rule(1, "中文回答", "回答使用中文", true);
        when(ruleRepo.findByScopeAndBuiltin(RuleScope.GLOBAL, false)).thenReturn(List.of(r));

        assertEquals(0, broken.migrateGlobalIfNeeded());

        assertFalse(r.isMigrated(), "写失败必须保持未迁移，DB 注入继续兜底");
        verify(ruleRepo, never()).save(any());
    }

    // ========== PROJECT 迁移（打开工作区时懒迁移） ==========

    @Test
    void 项目迁移导出到工作区自有规则文件() throws Exception {
        AgentRule r = rule(1, "接口规范", "所有接口返回 ApiResponse 包装", true);
        r.setScope(RuleScope.PROJECT);
        Path workspace = Files.createDirectories(dataDir.resolve("ws"));

        int migrated = service.migrateProjectRulesIfNeeded(List.of(r), workspace.toString());

        assertEquals(1, migrated);
        assertTrue(r.isMigrated());
        Path target = workspace.resolve(".lunargold/rules/migrated.md");
        String content = Files.readString(target, StandardCharsets.UTF_8);
        assertTrue(content.contains("所有接口返回 ApiResponse 包装"), content);
        verify(ruleRepo).save(r);
    }

    @Test
    void 项目迁移追加不覆盖已有内容() throws Exception {
        Path workspace = Files.createDirectories(dataDir.resolve("ws"));
        Path target = Files.createDirectories(workspace.resolve(".lunargold/rules")).resolve("migrated.md");
        Files.writeString(target, "已有约定：构建用 mvn", StandardCharsets.UTF_8);
        AgentRule r = rule(1, "新规则", "新增的规则内容", true);
        r.setScope(RuleScope.PROJECT);

        service.migrateProjectRulesIfNeeded(List.of(r), workspace.toString());

        String content = Files.readString(target, StandardCharsets.UTF_8);
        assertTrue(content.contains("已有约定：构建用 mvn"), "已有内容不能被覆盖");
        assertTrue(content.contains("新增的规则内容"));
    }

    @Test
    void 工作区缺失或路径非法时项目迁移跳过() throws Exception {
        AgentRule r = rule(1, "接口规范", "内容", true);
        r.setScope(RuleScope.PROJECT);

        assertEquals(0, service.migrateProjectRulesIfNeeded(List.of(r), "  "));
        assertEquals(0, service.migrateProjectRulesIfNeeded(List.of(r),
                dataDir.resolve("no-such-ws").toString()));
        assertFalse(r.isMigrated());
        verify(ruleRepo, never()).save(any());
    }
}
