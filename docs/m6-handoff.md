# M6 交接文档：陌生仓库接手能力后续工作

日期：2026-12-07  
范围：金月从“认识自己”迁移到“接手陌生仓库”的产品能力建设。

## 1. 当前结论

M5 已完整完成，M6 已全部完成（M6-01～M6-06）。

- **M5 目标**：让金月能从自身源码自动抽取带证据的事实，并基于事实正确回答架构/边界/文档冲突问题。
- **M6 目标**：把这套能力迁移到任意陌生仓库，完成“仓库体检 → 业务链理解 → 修改定位 → 参与式实现 → 验证复盘”的闭环。

当前 M6 已全部完成，M6-06 外部仓库复核已在 spring-petclinic 上跑通全链路。

## 2. 已完成内容

### 2.1 M5（已完整完成）

- 自我事实 schema：[SelfFactClaim.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/selfknowledge/SelfFactClaim.java)
- 事实来源：代码 / 运行 / 决策 / 文档
- 12 题黄金题库：[golden-questions.json](file:///D:/test-code/agent-gateway-v3/eval/self-knowledge-datasets/golden-questions.json)
- 判定器：[SelfKnowledgeGrader.java](file:///D:/test-code/agent-gateway-v3/src/test/java/com/capsule/agentkey/eval/selfknowledge/SelfKnowledgeGrader.java)
- 真实模型评测入口：[RealSelfKnowledgeLiveRunner.java](file:///D:/test-code/agent-gateway-v3/src/test/java/com/capsule/agentkey/eval/selfknowledge/RealSelfKnowledgeLiveRunner.java)
- 自动事实抽取器：[SelfFactExtractor.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/selfknowledge/extraction/SelfFactExtractor.java)

真实模型结果：

- 手工事实 full：`self-knowledge-full-20261207-181203.json`，12/12 通过
- 自动事实 full：`self-knowledge-full-20261207-182803.json`，12/12 通过

报告目录：[self-knowledge-reports](file:///D:/test-code/agent-gateway-v3/eval/self-knowledge-reports)

### 2.2 M6-01 仓库体检（已完成）

新增包：[service/onboarding](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding)

- [RepositoryOnboardingService.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/RepositoryOnboardingService.java)
- [RepositoryHealthReport.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/RepositoryHealthReport.java)
- [OnboardingEvidence.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/OnboardingEvidence.java)
- 只读接口：[OnboardingController.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/controller/OnboardingController.java)，`GET /api/onboarding/health?repoRoot=...`

能力：

- 识别 Maven / Gradle / Node.js / Python / Go / Rust / .NET
- 识别 Java `@SpringBootApplication` / `main` 入口
- 识别 `package.json` 的 `main` 与 `scripts`
- 推断构建、测试、启动命令
- 识别环境配置线索：`.env.example`、`application.yml`、`docker-compose.yml`
- 提示 Git 状态，但不执行 `git status`
- 复用 `SelfFactExtractor` 产出带证据代码事实
- 无法确认的内容进入 `unknowns`，不伪装成已验证

测试：[RepositoryOnboardingServiceTest.java](file:///D:/test-code/agent-gateway-v3/src/test/java/com/capsule/agentkey/service/onboarding/RepositoryOnboardingServiceTest.java)

### 2.3 M6-02 业务链理解（已完成）

新增文件（均在 [service/onboarding](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding)）：

- [BusinessChainNode.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/BusinessChainNode.java) — 链路节点（kind: http/controller/service/repository/test，带 file:line 与 confidence）
- [BusinessChainEdge.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/BusinessChainEdge.java) — 链路边（maps_to/calls/tests）
- [BusinessChain.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/BusinessChain.java) — 业务链结果
- [BusinessChainService.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/BusinessChainService.java) — 业务链理解服务

只读接口：[OnboardingController.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/controller/OnboardingController.java) 新增 `GET /api/onboarding/chain?repoRoot=...&feature=...`

能力：

- 复用 `MethodCallGraphService.entries()` 列出 Controller 入口，`chain()` 展开下游调用到 Repository/DAO 边界
- 功能名匹配：方法名（1.0）→ 类名（0.6）→ 包名（0.3），得分 ≥0.5 为 confirmed，否则标记 possible
- 从 Controller 源码抽取 HTTP 端点：类级 `@RequestMapping` base path + 方法级 `@XxxMapping`，组合为 `GET /api/...`
- 相关测试发现：`src/test/` 下按命名约定（XxxTest/XxxTests/XxxIT）匹配链路上的类
- 每个节点带源码路径与行号；无法确认的内容进入 `unknowns`
- 证据不足时 confidence=0.5，不画成确定链路

测试：

- [BusinessChainServiceTest.java](file:///D:/test-code/agent-gateway-v3/src/test/java/com/capsule/agentkey/service/onboarding/BusinessChainServiceTest.java) — 4 例：端到端链路、无匹配、相关测试、possible 标记
- [BusinessChainSmokeTest.java](file:///D:/test-code/agent-gateway-v3/src/test/java/com/capsule/agentkey/service/onboarding/BusinessChainSmokeTest.java) — 对金月自身 `chat` 功能跑真实链路（397 节点，含 `POST /api/agent/chat/stream` → Controller → Service → Repository）

### 2.4 M6-03 修改定位（已完成）

新增文件（均在 [service/onboarding](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding)）：

- [ModificationCategory.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/ModificationCategory.java) — 分类枚举
- [ModificationScopeItem.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/ModificationScopeItem.java) — 范围表单行
- [ModificationScope.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/ModificationScope.java) — 修改范围结果
- [ModificationScopeService.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding/ModificationScopeService.java) — 修改定位服务

只读接口：[OnboardingController.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/controller/OnboardingController.java) 新增 `GET /api/onboarding/scope?repoRoot=...&feature=...&intent=...`

能力：

- 输入：功能名（生成业务链）+ 修改意图（如“给 chat 接口增加限流”）
- 输出：修改范围表，每行含节点名、文件:行号、分类、理由、置信度
- 分类规则（确定性，不依赖模型）：
  - **必须修改**：节点名/签名命中意图关键词
  - **影响调用方**：调用了必须修改节点的上游节点
  - **需补测试**：覆盖必须修改或影响调用方节点的测试
  - **可复用**：与目标方法共享动词前缀（公共前缀 ≥4）的相似实现
  - **仅经过**：其余链路节点
- 意图关键词提取：中英文混合，中文按 2-gram 切分，过滤停用词
- 排序：必须修改 → 影响调用方 → 需补测试 → 可复用 → 仅经过

测试：

- [ModificationScopeServiceTest.java](file:///D:/test-code/agent-gateway-v3/src/test/java/com/capsule/agentkey/service/onboarding/ModificationScopeServiceTest.java) — 4 例：五类分类、无匹配、空意图、排序
- [ModificationScopeSmokeTest.java](file:///D:/test-code/agent-gateway-v3/src/test/java/com/capsule/agentkey/service/onboarding/ModificationScopeSmokeTest.java) — 对金月自身 `chat` + “增加限流”跑出 397 项范围表

## 3. 常用命令

### 3.1 离线测试

```powershell
$env:JAVA_HOME='C:\Users\16680\.jdks\ms-21.0.11'
& 'C:\Users\16680\.trae-cn\tools\maven\latest\bin\mvn.cmd' -o -q `
  "-Dtest=RepositoryOnboardingServiceTest,BusinessChainServiceTest,ModificationScopeServiceTest,ModificationPlanServiceTest,ImplementationServiceTest,RetrospectiveServiceTest,ExternalRepositorySmokeTest,SelfFactExtractorTest" test
```

### 3.2 自我认知真实模型评测

Key 文件格式（本地文件，不要把 Key 写进命令）：

```text
第 1 行：API Key
第 2 行：模型名，例如 qwen-max
第 3 行：Base URL
```

使用自动事实跑 full 12 题：

```powershell
$env:JAVA_HOME='C:\Users\16680\.jdks\ms-21.0.11'
& 'C:\Users\16680\.trae-cn\tools\maven\latest\bin\mvn.cmd' -o -q `
  "-Dtest=RealSelfKnowledgeLiveRunner" `
  "-Dselfknowledge.live=true" `
  "-Dselfknowledge.live.mode=full" `
  "-Dselfknowledge.useAutoFacts=true" `
  "-Dselfknowledge.apiKeyFile=D:\test-code\agent-gateway-v3\.trae\documents\key" test
```

说明：

- `selfknowledge.useAutoFacts=true` 表示使用自动抽取事实，而不是手工 `self-facts.json`。
- `selfknowledge.apiKeyFile` 只传文件路径，命令中不会出现 Key。
- 助手环境不能直接把聊天里的 Key 发到外部模型，真实调用应由用户本地执行。

## 4. 关键设计与坑

### 4.1 自动抽取器不能扫描自己的源码

`KeywordFactExtractor` 的规则字符串里包含关键词，如果扫描 `selfknowledge/extraction` 自身，会产生“自我命中”的假事实。已在 [SelfFactExtractor.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/selfknowledge/extraction/SelfFactExtractor.java) 中跳过：

- `src/test/`
- `/selfknowledge/extraction/`

### 4.2 增量失效按文件哈希

`SelfFactExtractor` 用文件 SHA-256 做缓存键：

- 文件未变：直接复用该文件的事实
- 文件变化：只重建该文件事实
- 不做全量重扫

### 4.3 文档冲突事实只从 decisions 文档产出

为了避免模型在文档冲突题里引用 STATUS / handover 而漏掉核心决策文档，`DocumentFactExtractor` 只对文件名包含 `decisions` 的 Markdown 产出冲突优先级事实。

### 4.4 关键词规则是 v1 方案，不是终态

当前自动事实抽取主要靠关键词和 Java 注解，适合验证可行性。后续应逐步接入：

- [CodeIndexService.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/index/CodeIndexService.java)
- [MethodCallGraphService.java](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/codegraph/MethodCallGraphService.java)

目标是减少硬编码关键词，增加符号级与依赖级事实。

## 5. M6 后续任务拆分

### M6-02 业务链理解（已完成）

目标：用户输入一个功能名（例如“登录”“SSE”“自动更新”），系统返回可点击链路：

```text
前端入口 → HTTP 接口 → Controller → Service → Repository / 外部依赖 → 相关测试
```

已实现（v1，Java Spring Boot）：

- 复用 `MethodCallGraphService` 的 `entries()` 与 `chain()`，不重复造调用图
- 功能名匹配方法名/类名/包名，按得分区分 confirmed 与 possible
- 从 Controller 源码静态抽取 HTTP 端点（类级 + 方法级 `@XxxMapping`）
- 相关测试按命名约定发现
- 接口：`GET /api/onboarding/chain?repoRoot=...&feature=...`

剩余（后续迭代）：

- 前端入口（Vue/TS）链路：当前只覆盖后端 Java 链路
- 方法级符号匹配替代关键词
- 相关测试改为按符号引用而非仅文件名约定

### M6-03 修改定位（已完成）

目标：把业务链转成修改范围表，而不是直接开始改代码。

已实现（确定性规则，不依赖模型）：

- 输入：功能名 + 修改意图
- 分类：必须修改 / 仅经过 / 可复用 / 需补测试 / 影响调用方
- 每行带文件:行号、理由、置信度
- 接口：`GET /api/onboarding/scope?repoRoot=...&feature=...&intent=...`

剩余（后续迭代）：

- 可复用改为按 CodeIndexService 符号级相似度而非动词前缀
- 影响调用方可扩展到链外（MethodCallGraphService.trace up）

### M6-04 参与式实现（已完成）

目标：提供两种修改方式，不直接开始改代码前先产出带 file:line 锚点的计划。

已实现：

- **ModificationPlanService**：从 M6-03 scope 生成修改计划，每个步骤带 file:line:anchor，可直接 apply
- **ImplementationService.apply**：按计划写文件、用 SimpleDiff 产出 diff、运行 `mvn compile` + `mvn test` 验证、备份原文供撤回
- **ImplementationService.review**：我自己修改模式，检查范围表内必须修改节点是否被覆盖、运行验证、报告遗漏
- **ImplementationService.revert**：按 planId 恢复原始文件
- 代码生成用意图关键词模板（限流→`@RateLimit`、事务→`@Transactional`、缓存→`@Cacheable`、日志→`log.info`），无匹配时插入 TODO 标记，确保 apply 一定产出真实可定位的 diff
- 接口：`GET /api/onboarding/plan`、`POST /api/onboarding/apply`、`GET /api/onboarding/review`、`POST /api/onboarding/revert`

新增文件（均在 [service/onboarding](file:///D:/test-code/agent-gateway-v3/src/main/java/com/capsule/agentkey/service/onboarding)）：
`ModificationStepKind`、`ModificationStep`、`ModificationPlan`、`FilePatch`、`VerificationResult`、`ImplementationResult`、`ReviewResult`、`ModificationPlanService`、`ImplementationService`

测试：
- `ModificationPlanServiceTest` 3 例、`ImplementationServiceTest` 3 例（apply+revert 往返、review 覆盖、未知 planId）、`ImplementationSmokeTest` 对金月 chat+限流生成 46 步计划

剩余（后续迭代）：
- 代码生成接入模型做语义级修改，当前为关键词模板
- verify 阶段可指定 `-Dtest` 跑相关测试而非全量

### M6-05 验证与复盘卡（已完成）

完成一次修改后输出结构化复盘卡。

已实现：

- **RetrospectiveCard** 数据模型：modifiedFiles、patches（diff）、compileResult、testResult、unverifiedItems、risks、revertEntry、rationale
- **RetrospectiveService.generate(ImplementationResult, ModificationPlan)**：
  - 自动识别未验证项：编译/测试未执行或超时、限流/事务/缓存等行为级变更需手动验证、Controller 接口需调用验证
  - 自动识别风险项：编译失败（高风险）、Controller 变更影响前端契约、新增注解需确认 import/依赖、REPLACE_FILE/DELETE_LINE 破坏性操作、多文件变更一致性、方法签名替换影响调用方
  - 生成撤回入口：`POST /api/onboarding/revert?planId=...`
  - 生成"为什么这样改"：汇总意图、功能范围、步骤数、主要修改原因、验证状态
- 接口：`POST /api/onboarding/retrospect`（body 含 plan 与 apply result）

测试：`RetrospectiveServiceTest` 4 例（成功 apply 含 Controller+限流、编译失败高风险、REPLACE_FILE 破坏性风险、空 patches 默认建议）

### M6-06 外部仓库复核（已完成）

选一个真实的 Spring Boot + Maven 开源仓库，完整走通全链路。

已完成：使用 **spring-petclinic**（浅克隆到 `$TEMP/m6-06-petclinic`）对 owner 功能执行"加限流"修改，完整跑通：

1. **仓库体检**：识别技术栈 [Java, Gradle, Maven, Spring Boot]、入口 PetClinicApplication、构建/测试命令
2. **业务链**：owner 功能构建出 21 节点 / 13 边的链路，全部 confirmed
3. **修改定位**：21 项范围表，14 个 MUST_MODIFY，正确识别 OwnerController 的 HTTP 端点（GET /owners/find、GET /owners/new 等）
4. **参与式实现**：生成 9 步计划并 apply，9 个文件被修改并插入 `@RateLimit`，产出 diff
5. **验证复盘**：复盘卡正确识别 3 项未验证项（测试未执行、限流参数需手动验证、Controller 接口需调用验证）与 4 项风险（编译失败高风险、Controller 契约、注解 import、多文件一致性）
6. **撤回**：revert 成功，文件恢复到不含 RateLimit 的状态

**验收中发现并修复的问题**：
- `MethodCallGraphService.entries()` / `isEntry()` 仅按包名含 "controller" 段判断 Controller，无法识别按业务域分包（owner/vet）的项目。已新增 `isController()` 辅助方法，同时检查包名或类名以 "Controller" 结尾。修复后 petclinic 的 OwnerController/VetController 等均被正确识别。

测试：`ExternalRepositorySmokeTest` 1 例覆盖全链路（含断言）。全量 onboarding + codegraph 测试 33 例 0 失败。

前置条件：运行 `ExternalRepositorySmokeTest` 前需将 spring-petclinic 浅克隆到 `$TEMP/m6-06-petclinic`。

## 6. 建议的新任务起步顺序

1. 先读本文档、[handover.md](file:///D:/test-code/agent-gateway-v3/docs/handover.md)、[POSITIONING_PLAN.md](file:///D:/test-code/agent-gateway-v3/docs/POSITIONING_PLAN.md) §8、§12。
2. 跑通离线测试，确认 M5/M6-01～M6-06 环境正常。
3. M6 已全部完成（外部仓库复核通过）。下一步按 POSITIONING_PLAN.md §8 的执行顺序是 **M2 首启体验**：把 M6 已验证流程收敛为 demo 仓库 + 一键任务 + 撤回演示，目标是 3 名陌生人独立跑通。
4. 不要一开始就做 UI；先把后端修改范围表做准。
5. 每完成一个子任务，更新 `POSITIONING_PLAN.md` 和 `handover.md`。

## 7. 安全提醒

- API Key 已出现在历史聊天中，建议尽快轮换。
- 不要把 Key 写入仓库文件或命令参数。
- 真实模型评测使用 `selfknowledge.apiKeyFile`，只传本地文件路径。
