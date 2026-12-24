# A1-05 代码理解：引用查找与 repo map 聚焦（已完成）

> 日期：2026-12-13。状态：已完成。关联：[A1 规格](../../.trae/specs/a1/a1.md)、[STATUS](../STATUS.md)、[handover](../handover.md)、[方法调用图](../architecture/11-method-call-graph.md)。
> 本轮只做离线单测与前端仿真验收，不跑真实模型与外部基准。

## 1. 开工前纠正的三处文档偏差

| 文档说法 | 实际情况 | 处理 |
|---|---|---|
| repo map 是一次性文本快照 | `CodeIndexService` 早已按文件 size + mtime 增量复用符号抽取，只重扫变更文件并清理已删除项 | 不再重复实现「增量」，只补「按子目录聚焦」与子树扫描 |
| LSP 只回传编译错误 | 现状是 javac（默认、离线）+ LSP（可选）双诊断 provider，二者都只做诊断，LSP 从未接入引用 | 不从 LSP 入手：需常驻语言服务器、生命周期与超时复杂、不可离线测试；改用项目已有的 javac 语法树路线 |
| A1-06 已完成（`edit_files`） | 写工具 `edit_files` 未登记进任何写工具枚举：手动审批档不弹审批、遗留 READ_ONLY 档仍可写、`#scope` 不拦越界路径 | 本轮先修，见 §2 |

## 2. 先修 `edit_files` 免审批缺口

| 位置 | 改动 |
|---|---|
| `ToolRegistry.WRITE_TOOLS` | 增加 `edit_files`，READ_ONLY 权限档不再向模型暴露 |
| `ToolApprovalRegistry.riskOf` | 增加 `edit_files` → `WRITE`，恢复手动审批 |
| `ScopeConstraintService` | `FILE_TOOLS` 增加 `edit_files`；路径提取改为返回列表，逐条校验 `edits[].path` |
| `ReActAgentService.buildApprovalPreview` | 新增 `edit_files` 分支：按文件拼接 diff、汇总增删行数，避免回退成裸 JSON |

单测：`ToolApprovalRegistryTest` 增加 `edit_files` 风险断言；`ScopeConstraintServiceTest` 增加「任一文件越界即拦截」「全部在 scope 内放行」两例。

## 3. 新增只读工具 `find_references`

- 参数：`symbol`（必填，单个标识符）、`path`（可选子目录）、`limit`（默认 100，上限 500）。
- 流程：词边界文本预筛缩小候选文件 → Java 文件用 javac `parse()`（`Trees` + `TreePathScanner`）区分「声明 / 引用」→ 其他语言按文本近似并标注。
- 精度：注释与字符串里的同名内容不计入；声明类型区分类/接口/枚举/记录/注解/方法/构造器/字段/参数。
- 边界：复用 `workspace.max-list-depth` 与 `workspace.max-scan-files`；超过返回上限或扫描预算时 `truncated=true` 并在结果里说明；软链接读取前做工作区越界校验。
- 失败降级：没有 javac 或解析失败时回退文本匹配，不抛异常、不中断 ReAct。

关键实现：`service/codegraph/JavaReferenceAnalyzer`（单文件 AST 扫描）、`service/codegraph/CodeReferenceService`（遍历、预算、格式化）、`tool/FindReferencesTool`。

## 4. 新增只读工具 `repo_map`（子目录聚焦）

- `CodeIndexService.snapshot(root, options, subPath)`：从子目录起算深度；缓存仍按工作区相对路径保存，**子树扫描不清理**子目录之外的缓存。
- `RepoMapService.build(root, subPath)`：聚焦渲染并去掉子目录前缀。
- `tool/RepoMapTool`：`path` 可选，用于系统提示地图被截断或需要深入深层目录时。
- 解决的现实问题：默认 `maxDepth=8` 会漏掉 `src/main/java/com/x/service/codegraph/...` 这类深层源码；全量地图受字符预算截断后没有下钻手段。

## 5. 为什么不做 rename

- 只有语法级信息，没有 attribution：同名局部变量、字段与重载无法可靠消歧，自动重命名会改错。
- rename 是写操作，要接审批、ChangeSet、按轮撤回与并发冲突检测，成本高于收益；`edit_files` 已覆盖跨文件改写。
- 折中路径：先 `find_references` 看影响面，再用 `edit_files` 按 `oldText` 精确修改。若后续仍要做，应单独立项，基于引用结果 + 用户确认做半自动 rename。

## 6. 验证

| 项 | 结果 |
|---|---|
| 后端定向 | `CodeReferenceServiceTest` 6 例、`CodeIndexServiceTest` 8 例、`RepoMapServiceTest` 8 例、`ScopeConstraintServiceTest` 15 例、`ToolApprovalRegistryTest` 15 例、`ToolRegistryTest` 5 例、`ReActRepoMapInjectionTest` 3 例全部通过 |
| 后端全量 | `mvn -o test`：见 §7 |
| 前端 | `vue-tsc --noEmit` 通过；`executionTimeline.test.ts` + `ExecutionTimeline.test.ts` 共 5 例通过 |
| 浏览器（Playwright + Edge） | `e2e/execution-summary.spec.ts` 通过；时间线显示「查找引用 A」「查看结构 src」，摘要为「已读取 2 个文件，编辑 3 个文件，搜索 1 次，查找文件 1 次，查找引用 1 次，查看结构 1 次，查看 1 次目录」；截图 `frontend/test-results/a1-execution-summary.png` |
| 真实模型小样本 | `deepseek-flash`（DeepSeek 兼容端点）1 例 PASS：工具序列 `find_references → repo_map → read_file ×4`，答案准确列出 2 处调用（`OrderController.java:7`、`OrderReportService.java:7`）并识别出无关的 `CacheService.save` 与无调用者；prompt 12550 / completion 747 tokens，约 9 秒；报告 `eval/runtime-reports/code-understanding-20261213-172800-353.json` |

## 7. 全量回归

`mvn -o test`：**1123 例，失败 1 例，跳过 18 例**。唯一失败是 `ExternalRepositorySmokeTest.fullPipelineOnPetclinic`——需要本地 petclinic 检出，属既有环境依赖，与本轮改动无关（AppContainer 相关用例已随沙箱收口删除，所以总数低于 12-12 的 1153）。

## 8. 剩余与观察点

- 真实模型已确认会主动用：`deepseek-flash` 首轮先 `find_references(symbol="save")`、再 `repo_map` 补上下文，最后用 `read_file` 复核 4 个文件；没有退回 `search_files` 猜。
- 复跑命令（缺 Key 自动跳过，不进常规测试套件）：

```
$env:LUNARGOLD_LIVE_API_KEY='...'; $env:LUNARGOLD_LIVE_BASE_URL='https://api.deepseek.com'
$env:LUNARGOLD_LIVE_MODEL='deepseek-flash'
mvn -o -Dtest=CodeUnderstandingLiveRunner test
```

- `find_references` 按名字匹配，不区分重载与作用域；本次模型靠「列出所有同名声明」自行识别了 `CacheService.save` 歧义。更强精度需接 LSP references（要解决语言服务器生命周期、离线测试与超时），暂不做。
- `repo_map` 子目录聚焦尚未按目录均分字符预算，超大子目录仍可能截断；等真实仓库出现截断问题再改。
- `find_references` 对每个候选文件 `readAllLines`，超大文件会整读；与 `search_files` 同口径，后续可一起改流式逐行。
- `search_files` 保留：它负责文本/正则/配置值搜索，`find_references` 只认单个标识符且跳过文档与 JSON；两者描述已加路由提示，避免模型混用。
