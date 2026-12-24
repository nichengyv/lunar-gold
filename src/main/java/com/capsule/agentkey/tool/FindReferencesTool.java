package com.capsule.agentkey.tool;

import com.capsule.agentkey.config.Capability;
import com.capsule.agentkey.entity.Project;
import com.capsule.agentkey.service.ProjectService;
import com.capsule.agentkey.service.codegraph.CodeReferenceService;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;

/** 查符号在哪声明、在哪被引用；改公共方法/类之前先查影响面。 */
@Component
@Slf4j
public class FindReferencesTool implements BaseTool {

    private final ProjectService projectService;
    private final CodeReferenceService codeReferenceService;

    public FindReferencesTool(ProjectService projectService, CodeReferenceService codeReferenceService) {
        this.projectService = projectService;
        this.codeReferenceService = codeReferenceService;
    }

    @Override
    public String getName() { return "find_references"; }

    /** 只读，可与连续只读调用并发 */
    @Override
    public boolean readOnly() { return true; }

    @Override
    public Capability requiredCapability() { return Capability.LOCAL_WORKSPACE; }

    @Override
    public String getDescription() {
        return "查找一个符号（类名/方法名/字段名）在哪声明、在哪被引用或调用。" +
                "改公共方法签名、类名或字段前，先用它确认影响面，不要靠 search_files 逐次猜。" +
                "检测到本地语言服务时优先用 LSP 精确查找（TypeScript/JavaScript、Python、Java、Go、Rust）；" +
                "未安装或调用失败会显式降级为 Java 语法树 + 其他语言词边界近似，结果里会标注来源。" +
                "symbol 只传单个标识符，如 'save'，不要传 'OrderService.save'。";
    }

    @Override
    public Map<String, Object> getParametersSchema() {
        Map<String, Object> schema = new HashMap<>();
        schema.put("type", "object");
        Map<String, Object> props = new HashMap<>();

        Map<String, Object> symbol = new HashMap<>();
        symbol.put("type", "string");
        symbol.put("description", "要查找的单个标识符，如 'OrderService'、'save'、'orderId'");
        props.put("symbol", symbol);

        Map<String, Object> path = new HashMap<>();
        path.put("type", "string");
        path.put("description", "可选，限定在某个工作区子目录内查找，如 'src/main/java'；留空表示整个工作区");
        props.put("path", path);

        Map<String, Object> limit = new HashMap<>();
        limit.put("type", "integer");
        limit.put("description", "可选，最多返回多少处，默认 100，最大 500");
        limit.put("minimum", 1);
        limit.put("maximum", 500);
        props.put("limit", limit);

        schema.put("properties", props);
        schema.put("required", new String[]{"symbol"});
        return schema;
    }

    @Override
    public ToolResult execute(JsonNode arguments) {
        try {
            WorkspaceContext ctx = WorkspaceContext.get();
            if (ctx == null) return ToolResult.fail("工作区上下文丢失");
            Project p = projectService.getOwned(ctx.userId(), ctx.projectId());
            if (p.getWorkspacePath() == null) return ToolResult.fail("项目未绑定工作区");

            String symbol = arguments.path("symbol").asText();
            String path = arguments.path("path").asText("");
            int limit = arguments.path("limit").asInt(100);
            CodeReferenceService.ReferenceResult result =
                    codeReferenceService.findReferences(p.getWorkspacePath(), symbol, path, limit);

            if (result.total() == 0) {
                StringBuilder empty = new StringBuilder();
                empty.append("没有找到「").append(result.symbol()).append("」的声明或引用（已扫描 ")
                        .append(result.scannedFiles())
                        .append(" 个源码文件；Java 精确匹配，其他语言按词边界近似）。");
                if (result.note() != null) {
                    empty.append("\n说明：").append(result.note());
                }
                empty.append("\n可用 find_files 确认符号所在文件，或换一个更完整的名字。");
                return ToolResult.ok(empty.toString());
            }
            StringBuilder sb = new StringBuilder();
            sb.append("找到「").append(result.symbol()).append("」").append(result.total())
                    .append(" 处（声明 ").append(result.declarations())
                    .append("、引用 ").append(result.references());
            if (result.fromLsp()) {
                sb.append("；LSP: ").append(result.serverId());
            }
            sb.append("；扫描 ").append(result.scannedFiles()).append(" 个源码文件）：\n");
            if (result.note() != null) {
                sb.append("说明：").append(result.note()).append('\n');
            }
            for (CodeReferenceService.FileRefs file : result.files()) {
                sb.append(file.path());
                if (file.approximate()) {
                    sb.append("（文本近似）");
                }
                sb.append('\n');
                for (CodeReferenceService.Occurrence occurrence : file.occurrences()) {
                    sb.append("  ").append(occurrence.line()).append(": [")
                            .append(occurrence.detail()).append("] ")
                            .append(occurrence.snippet()).append('\n');
                }
            }
            if (result.truncated()) {
                sb.append("（结果已截断：达到返回上限或扫描预算，可能不完整；可缩小 path 或调大 limit）\n");
            }
            return ToolResult.ok(sb.toString());
        } catch (Exception e) {
            return ToolResult.fail(e.getMessage());
        }
    }
}
