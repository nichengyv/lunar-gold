# 11 方法级调用图与数据流（M4 技术设计）

> 更新日期：2026-11-30 · 状态：M4a-1 已实现（`JavaMethodAnalyzer` + `MethodCallGraphAssembler` + 金标准夹具），M4a-2 / M4a-3 未开工。
> 关联：[定位与路线图](../POSITIONING_PLAN.md)（M4）、[API 与事件流](05-api-sse.md)、[数据与持久化](08-data-persistence.md)、[decisions](../decisions-remediation-and-positioning.md)。
> 本文只描述 M4 的设计与验收口径；原一期模块/包/类型依赖图已随决策 #24 移除，当前只保留方法级调用图与文件链路。

## 0. 结论先行

| 问题 | 结论 |
|---|---|
| 要不要「把功能全部拆开」 | 不要。抽取是**代码结构解析**，成本随代码量线性增长，与业务功能数量无关；不调用模型 |
| 方法级调用边 | Java 用 JDK 自带 javac 解析器（零新增依赖）做**语法级抽取 + 工程内符号解析** |
| 不做全量 attribution | 桌面端没有完整依赖 classpath，强行 attribution 会产生大量假边；宁可少一条边，不猜 |
| 数据流 | 只做直接可见的三类（实参→形参、返回值→局部变量、字段读写），全部标注「推断」，不做不动点分析 |
| 跨前后端 | 用「前端调用字面量 ↔ 后端 mapping 注解」匹配路由，单独作为 M4b，不阻塞 M4a |
| 存储 | 内存缓存按代码版本指纹失效，**不新增数据库迁移**；需要跨重启缓存时再评估 V30 |

## 1. 目标与非目标

### 1.1 目标

1. 点击包 → 看到类；点击类 → 看到方法列表（签名、行号、入/出度）。
2. 选中方法 → 以它为中心展开上下游调用链，默认 2 层、可调到 6 层。
3. 每条调用边能回答：谁调谁、第几行、传了哪些实参、置信度。
4. 类级/包级视图能把方法边聚合为「类与类」的边，并标注调用次数。
5. 有界：任何仓库、任何点击都不会让后端或渲染卡死。

### 1.2 非目标

- 不做运行时追踪（不启动被测应用、不插桩）。
- 不做全仓库一次性方法图渲染（节点上万时无意义）。
- 不做精确数据流（Soot/WALA 级不动点求解）。
- 不保证框架魔法（Spring 代理、反射、事件总线、动态 SQL）可见。

## 2. 用户场景与交互

目标场景：定位「一个功能的数据完整传输路径」。

```text
前端 api/orders.ts:createOrder()
  → POST /api/orders                     （M4b 路由桥接）
  → OrderController.create(OrderRequest) （M4a 方法边）
  → OrderService.save(Order)             （M4a）
  → OrderRepository.insert(Order)        （M4a）
  → 数据库
```

交互层级从现有三级扩展为四级：

| 层 | 现有 | M4 增量 |
|---|---|---|
| 模块 | 泳道视图 | 不变 |
| 包 | 包内类型 | 不变 |
| 类型 | 类型节点 | 点击类型 → 右侧方法列表 |
| 方法 | 无 | 选中方法 → 追踪视图 |

追踪视图（替换画布内容，面包屑返回）：

```text
[调用方方法]  ←── 上游（direction=up）
      ↓
[当前方法]    ←── 高亮焦点
      ↓
[被调方法]    ←── 下游（direction=down）
```

- 顶部：方法签名、文件:行、入/出度、层级滑杆（1–6）、方向切换（上游/下游/双向）。
- 边标签：`arg0 → req`、`返回值 → order`（M4c 才有）；M4a 至少显示参数个数。
- 截断提示：`已省略 37 条（超过单节点上限 50）`，点击可单独展开。
- 置信度：解析到工程内唯一目标 = 实线；仅按名称匹配/接口分发 = 虚线并标「推断」。

## 3. 数据模型

语言无关 schema 沿用一期，新增方法、路由与数据边。

### 3.1 节点

```text
METHOD   id = "m:<fqn>#<name>(<paramTypes>)"   例：m:com.x.OrderService#save(com.x.Order)
         name, ownerTypeId, signature, returnType, file, line, modifiers, external
ROUTE    id = "r:<METHOD> <path>"              例：r:POST /api/orders
         path, httpMethod, handlerMethodId
```

- `paramTypes` 使用**原始类型名**（去泛型），保证 id 稳定、可跨版本比较。
- 构造器视为 `<init>`；静态初始化块不建节点。
- 外部方法（JDK/三方）不建节点，只计入 `externalCalls` 统计，避免图膨胀。

### 3.2 边

```text
CALL      from=methodId, to=methodId, kind=CALL, line, confidence, argCount, argMappings[]
CONTAINS  type → method（用于聚合与层级过滤）
ROUTE_CALL tsCallSite(file,line) → route（M4b，跨语言桥）
DATA      ARG_TO_PARAM / RETURN_TO_LOCAL / FIELD_READ / FIELD_WRITE（M4c，confidence ≤ 0.8）
```

聚合规则（只在展示层做，不落数据）：

| 视图 | 聚合方式 | 标签 |
|---|---|---|
| 类级 | 按 `ownerTypeId` 合并方法边 | `调用 12 次` |
| 包级 | 再按包合并 | `调用 34 次` |

## 4. 抽取流程

### 4.1 复用现有管线

```text
CodeIndexService.snapshot(root)          // 文件枚举、深度/数量预算（已有）
  → 逐文件事实（新增方法/调用点）        // 按 size+mtime 缓存（沿用一期）
  → 版本指纹（文件路径+大小+时间）        // 已有
  → 组装方法图（仅当查询时）              // 不常驻
```

现有 `CodeIndexService` 提供文件枚举、解析缓存与版本哈希，`JavaSourceAnalyzer` / `JavaMethodAnalyzer` 负责源码事实；M4 的方法图由 `MethodCallGraphService` 按查询组装，不再依赖已随决策 #24 删除的 `CodeGraphService`，避免再造一套扫描逻辑。

### 4.2 解析器

新增 `service/codegraph/JavaMethodAnalyzer.java`：

- 用 JDK 自带 `com.sun.source.*`（`JavacTask.parse()`）解析，**零新增依赖**，不引入 JavaParser。
- 只 parse、不 analyze：不依赖 classpath，不会因缺 Spring 依赖产生错误边。
- 提取：
  - 方法声明：名称、参数类型、返回类型、行号、修饰符；
  - 方法体中的 `MethodInvocationTree`：接收者表达式、方法名、实参个数、行号；
  - `NewClassTree`（构造器调用）、`MemberReferenceTree`（方法引用，低置信度）。

### 4.3 目标解析顺序

对每个调用点，按以下顺序解析到工程内唯一方法，命中即停：

1. 同类 `this.foo()` / 无接收者 `foo()`；
2. 接收者是 `this` / `super` / 已声明局部变量或参数（用轻量作用域表记录 `Type var`）；
3. 接收者是工程内类型名（静态调用）；
4. 同包同名类型；
5. 显式 import；
6. 单命中通配 import；
7. 父类/接口方法（沿 `extends`/`implements` 边向上查，标 `confidence=0.8`）。

重载消解只按**实参个数**做第一层过滤；同个数多候选时，若参数类型无法静态确定则**不建边**（记 `unresolvedCalls`）。宁可少边，不造假边。

### 4.4 缓存与失效

- `FileFacts` 按 `size + mtime` 缓存，文件删除时清理（沿用一期 `purgeMissing`）。
- 组装后的方法图按 `version` 缓存一份（单工作区 LRU=1）；版本变化重建。
- 无数据库写入；重启后重新解析（冷启动成本见 §7）。

## 5. 服务端接口

只在现有 `ArchitectureController` 增两个只读端点，能力门控保持 `LOCAL_WORKSPACE`，统一 `ApiResponse<T>`。

```http
GET /api/projects/{projectId}/architecture/methods?type=<fqn>
→ { methods: [{ id, name, signature, line, inbound, outbound, externalCalls }], truncated }

GET /api/projects/{projectId}/architecture/trace
    ?method=<methodId>&direction=both|up|down&depth=4&maxNodes=200
→ {
    root: methodId,
    nodes: [{ id, kind, name, signature, owner, ownerName, file, line, depth, dir }],
    edges: [{ from, to, kind, line, confidence, argCount, args? }],
    truncated: boolean,
    stats: { methods, visited, unresolvedCalls, version }
  }
```

约束：

- `depth` 上限 6，`maxNodes` 上限 300；超限返回 `truncated=true` 而非报错。
- 单方法下游展开上限 50，超出聚合为 `+N` 占位节点（前端可点击继续展开）。
- 响应按 `id` 排序，保证同一版本可复现；payload 目标 < 2 MB。
- 新增端点必须同步 `PublicApiCatalog.DECLARED` 与 `src/test/resources/contract/public-api.json`。

## 6. 前端

改动点：

| 文件 | 改动 |
|---|---|
| `api/architecture.ts` | 新增 `fetchMethods` / `fetchTrace` 与类型 |
| `ArchitecturePanel.vue` | 类型节点点击 → 方法列表；方法 → 追踪视图；面包屑加一级 |
| `MethodTracePanel.vue`（新增） | 追踪画布：上游/下游分层、深度滑杆、截断提示 |
| 布局 | 追踪视图按调用方向分层（上游在上、下游在下），同层换行沿用一期 |

- 追踪视图复用一期的缩放/拖拽/选中与关系面板，不另写一套画布。
- 类级聚合视图在现有类型层增加「显示调用边」开关，标签为 `调用 N 次`。
- 空态：`该类没有可解析的调用关系` + `unresolvedCalls` 数量说明原因。

## 7. 性能预算与降级

| 指标 | 预算 | 超限行为 |
|---|---|---|
| 冷启动解析（1000 文件） | < 5s | 按文件数预算截断，标 `limited` |
| 单文件增量 | < 50ms | — |
| 方法图组装（10k 方法 / 100k 边） | < 1s | 复用版本缓存，不重复组装 |
| trace 查询 | < 100ms（p95） | 降 depth / maxNodes |
| 内存 | < 200MB | 文件事实按大小上限跳过（沿用 512KB） |
| 前端首屏 | < 2s | 只拉 trace 子图，不拉全图 |

降级顺序：减深度 → 减单节点扇出 → 只保留类级聚合边 → 提示「仓库过大，仅显示两层」。

## 8. M4b：跨前后端桥接（已实现，2026-12-11）

- 前端抽取：`http/axios/api/request/client/service` 的 `get/post/put/delete/patch('<literal>')` 与 `fetch('<literal>', { method })`；只认字符串字面量，含 `${...}` 的模板拼接不猜。
- 后端抽取：类级 `@RequestMapping` + 方法级 `@GetMapping/@PostMapping/...` 拼接完整路径；支持 `{id}` 占位符与路径段匹配。
- 匹配：`HTTP 方法 + 归一化路径` 唯一命中才建 `ROUTE_CALL`；同一路由多个处理器时按未匹配处理，并在 `file-chain` 的 `unmatchedRoutes` 中计数。
- UI：资源管理器里的右键链路入口已移除，后端文件链路接口保留；需要链路数据时直接调用 `/api/projects/{id}/architecture/...`。前端节点标 `FE`，跨端边为蓝色虚线并标 `HTTP`；不承诺请求体字段映射（属 M4c）。

## 9. M4c：数据边与诚实边界

只做三类**直接**关系：

1. `实参 → 形参`：调用点第 i 个实参是简单变量/字面量/`new T(...)` 时，连到目标方法第 i 个形参。
2. `返回值 → 局部变量`：`Type x = a.foo()` 时连 `foo` 返回类型到 `x` 的声明。
3. `字段读写`：`this.f` / `obj.f` 的直接读写，按声明类型连边。

统一约束：

- 置信度 ≤ 0.8，UI 必须显示「推断」标记；不可作为唯一结论。
- 不追踪集合元素、跨方法别名、反射、AOP 代理、事务代理。
- 不实现不动点/污点分析；不承诺「数据一定流到这里」。

## 10. 测试方案

| 层 | 用例 |
|---|---|
| 解析单测 | 重载、构造器、静态调用、链式调用、lambda 内调用、方法引用、内部类、静态 import、varargs |
| 解析单测 | 无法确定接收者类型 → 不建边并计入 `unresolvedCalls` |
| 图组装 | 类级/包级聚合计数；版本变化后缓存失效；删除文件后边消失 |
| trace | 深度/节点上限、环检测、确定性排序、`truncated` 标记 |
| 契约 | 新端点进 `PublicApiCatalog` 与契约 JSON，漂移守卫通过 |
| 前端 | 方法列表渲染、追踪视图分层、截断提示（Vitest） |
| 性能 | 生成 1000 类 / 20k 方法夹具，冷启动与 trace 达 §7 预算 |

金标准夹具：`src/test/resources/fixtures/callgraph/` 放一个可人工核对的小工程，人工标注期望边（含 1 条 interface → impl、1 条重载、1 条 lambda）。

## 11. 里程碑与验收

| 阶段 | 内容 | 出口 |
|---|---|---|
| M4a-1 | `JavaMethodAnalyzer` + 事实缓存 + 单测 | 夹具边与人工标注一致 |
| M4a-2 | `MethodCallGraphService` + `/methods` + `/trace` | trace 有界、< 100ms、契约测试通过 |
| M4a-3 | 前端方法列表 + 追踪视图 | 一个真实功能能从 Controller 追到 Repository |
| M4b | 前端调用 ↔ 后端路由桥接（已实现，2026-12-11） | 一条真实请求从前端追到 Controller |
| M4c | 数据边（推断） | 抽样 10 条链路，人工判断「合理」≥ 8 条 |

M4a 完成前不改动一期 `/graph` 的行为与响应结构，避免前端回归。

## 12. 风险与缓解

| 风险 | 缓解 |
|---|---|
| 语法级解析漏边（接收者类型推断不出） | 明确展示 `unresolvedCalls`；优先补常见模式（局部变量、参数、静态调用） |
| 重载歧义导致错边 | 只在唯一候选时建边，同个数多候选直接放弃 |
| Spring 代理/反射断链 | 文档与 UI 标注「静态可见」；不承诺运行时分发 |
| 大仓内存与耗时 | 文件数与字节上限沿用一期；trace 按需查询；类级聚合兜底 |
| 数据流误导 | 强制「推断」标记 + 置信度上限 0.8；不作为单独结论 |
| UI 再次变成毛线球 | 只渲染 trace 子图；单节点扇出上限 50 + 折叠 |

## 13. 关键决策

| 决策 | 理由 |
|---|---|
| 用 JDK 自带 javac 解析，不用 JavaParser | 零新增依赖，避免 SBOM 与打包体积增加 |
| 只 parse 不 analyze | 桌面端无完整 classpath；attribution 失败会产生大量错误边 |
| 不落库 | 代码随时变化，图必须跟版本走；内存缓存 + 版本指纹已够用 |
| 不做全量数据流引擎 | 成本与收益不匹配；直接边已能回答大多数「这数据从哪来」 |
| 数据流必须标「推断」 | 静态分析无法证明运行时行为，避免误导 |
| 跨端匹配只认字面量 | 模板拼接无法确定，猜测会制造假链路 |
