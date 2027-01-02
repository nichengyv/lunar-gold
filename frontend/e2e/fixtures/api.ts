import type { Page } from '@playwright/test';
import type { ChangeSetView, WorkspaceGitSummary } from '../../src/types/api';
import type { CommandSettingsState } from '../../src/api/settings';

/**
 * P5-11-1：E2E 后端仿真。
 *
 * 原计划是启动一个 e2e profile 的 Spring 后端（嵌入 PG + ScriptedAgentClient），
 * 但 ScriptedAgentClient 位于 test scope、桌面端登录依赖本机令牌文件，
 * 在 Playwright 外部进程里复现成本高且不稳定。这里改为在浏览器层拦截 /api/**，
 * 用确定性夹具驱动真实前端组件、store、SSE 解析与交互，
 * 覆盖 UI 回归目标；后端契约本身已由 ChangeSetServiceTest 等单测覆盖。
 */
export const E2E_TOKEN = 'e2e-token';

export const E2E_PROJECT = {
  id: 1,
  name: 'E2E 工作区',
  workspacePath: 'D:\\e2e-workspace',
  defaultFlag: true,
  defaultPermission: 'AUTO'
};

/** B6b：默认 Git 摘要（标题栏微标基线场景：main 分支 3 个未提交改动） */
export const E2E_GIT_SUMMARY: WorkspaceGitSummary = {
  isGitRepo: true,
  branch: 'main',
  dirtyCount: 3
};

const ok = (data: unknown = null) => ({ code: 200, message: 'ok', data });

export function changeSetFixture(overrides: Partial<ChangeSetView> = {}): ChangeSetView {
  const base: ChangeSetView = {
    sessionId: 1,
    projectId: 1,
    runFilter: null,
    status: 'UNVERIFIED',
    statusLabel: '未验证',
    accepted: false,
    verification: { status: 'UNVERIFIED', label: '未验证', message: null, commands: [] },
    approvals: {
      requested: 1,
      resolved: 1,
      items: [{ approvalId: 'ap-1', tool: 'write_file', decision: 'APPROVE', runId: 101, turnId: 'turn-e2e' }]
    },
    totals: { files: 1, additions: 2, deletions: 1, pending: 1, accepted: 0, reverted: 0 },
    runs: [
      {
        runId: 101,
        turnId: 'turn-e2e',
        state: 'SUCCEEDED',
        prompt: '修改 demo.ts',
        completion: { status: 'UNVERIFIED', reason: 'NO_VERIFICATION', filesChanged: true },
        verification: { status: 'UNVERIFIED', label: '未验证', message: '没有可用的验证命令', commands: [] },
        approvals: [],
        files: 1,
        additions: 2,
        deletions: 1
      }
    ],
    changes: [
      {
        id: 9001,
        runId: 101,
        turnId: 'turn-e2e',
        filePath: 'src/demo.ts',
        action: 'modify',
        source: 'agent',
        additions: 2,
        deletions: 1,
        diffText: '@@ -1 +1 @@\n-old\n+new',
        status: 'PENDING'
      }
    ],
    continuePrompt: ''
  };
  return { ...base, ...overrides };
}

export type ApiMockOptions = {
  sessions?: unknown[];
  messages?: Record<number, unknown[]>;
  /** 断点恢复成功后再拉会话历史时返回的完整消息（模拟后端已落库的完整回答） */
  messagesAfterRecovery?: Record<number, unknown[]>;
  runningRuns?: unknown[];
  /** P7-05：运行事件按轮询次数返回不同快照，用于「运行中 → 终态」的断流恢复 */
  runEvents?: Record<number, unknown | ((poll: number) => unknown)>;
  /**
   * P7-05：是否预置本地令牌。桌面端默认由 /api/desktop/token 自动换取，
   * 置 false 可覆盖路由守卫的本地令牌引导路径。
   */
  seedToken?: boolean;
  /** 聊天 SSE 响应体；函数形式可按请求体动态生成 */
  stream?: string | ((body: Record<string, unknown>, attempt: number) => string);
  /** 流式响应前的延迟，用于「生成中停止」场景 */
  streamDelayMs?: number;
  changeSet?: ChangeSetView | null;
  changeSetAfterChange?: ChangeSetView | null;
  pendingChanges?: unknown[];
  revertResult?: unknown;
  /** P5-10-2：会话内审批历史，按 sessionId 返回 */
  approvalHistory?: Record<number, unknown[]>;
  /** P5-10-2：批量允许返回的批次与完成项；默认原样返回请求中的 approvalIds */
  batchId?: string;
  batchResolvedIds?: string[];
  /** P5-11-2：体验诊断页使用的当前用户后端聚合快照 */
  experienceMetrics?: unknown;
  /** A1-09：会话统计面板快照；不传时返回 null，追踪面板保持空态 */
  sessionStats?: unknown;
  /** M3 第三阶段：未完成文件写入 WAL 列表；不传时为空数组 */
  fileWalPending?: unknown[];
  /** M3 第三阶段：WAL 处理响应；不传时按 action 返回成功 */
  fileWalResolve?: (id: string, action: string, url: URL) => unknown;
  /** B5b：命令安全规则初始值 */
  commandSettings?: CommandSettingsState;
  /** B5b：PUT 保存时返回 400 的错误文案 */
  commandSaveError?: string;
  /** B6b：工作区 Git 摘要；null 表示非 Git 仓库，'not-found' 返回 404，函数可按请求次数与项目 id 动态返回 */
  gitSummary?:
    | WorkspaceGitSummary
    | null
    | 'not-found'
    | ((requestCount: number, projectId: number) => WorkspaceGitSummary | null);
  /** B6b：多工作区切换场景的项目列表；默认只有 E2E_PROJECT */
  projects?: Array<typeof E2E_PROJECT>;
};

export const defaultCommandSettings: CommandSettingsState = {
  mode: 'restricted',
  shellType: 'powershell',
  shellMode: false,
  allow: 'mvn test\nnpm run *',
  deny: 'rm -rf *',
  defaultAllow: ['git status', 'npm test', 'mvn test'],
  builtinDeny: ['format *', 'shutdown', 'reg delete *']
};

export function defaultStream(): string {
  return [
    'event: session_id\ndata: 1\n\n',
    'event: run_id\ndata: 101\n\n',
    'event: turn_id\ndata: turn-e2e\n\n',
    `event: content\ndata: ${JSON.stringify({ text: '你好，我是 E2E 助手。' })}\n\n`,
    'event: done\ndata: {}\n\n'
  ].join('');
}

export function approvalStream(): string {
  return [
    'event: session_id\ndata: 1\n\n',
    'event: run_id\ndata: 102\n\n',
    'event: turn_id\ndata: turn-approval\n\n',
    `event: content\ndata: ${JSON.stringify({ text: '准备写入文件。' })}\n\n`,
    `event: approval_required\ndata: ${JSON.stringify({
      approvalId: 'ap-1',
      tool: 'write_file',
      risk: 'WRITE',
      label: '写入文件',
      preview: { kind: 'write', path: 'src/demo.ts', newFile: false, additions: 1, deletions: 0, diff: '@@\n+hello' },
      expiresAt: Date.now() + 120_000
    })}\n\n`
  ].join('');
}

/** P5-10-2：同一轮内多个审批，用于 J/K 与批量允许场景 */
export function multiApprovalStream(
  items: Array<{
    id: string;
    tool: string;
    risk: string;
    path?: string;
    command?: string;
    newFile?: boolean;
    additions?: number;
    deletions?: number;
    diff?: string;
  }>
): string {
  return [
    'event: session_id\ndata: 1\n\n',
    'event: run_id\ndata: 102\n\n',
    'event: turn_id\ndata: turn-approval\n\n',
    `event: content\ndata: ${JSON.stringify({ text: '准备执行多项操作。' })}\n\n`,
    ...items.map((item) => {
      const preview = item.command
        ? { kind: 'command', command: item.command }
        : {
            kind: 'write',
            path: item.path ?? 'src/demo.ts',
            newFile: item.newFile ?? false,
            additions: item.additions ?? 1,
            deletions: item.deletions ?? 0,
            diff: item.diff ?? '@@\n+hello'
          };
      return `event: approval_required\ndata: ${JSON.stringify({
        approvalId: item.id,
        tool: item.tool,
        risk: item.risk,
        label: item.tool,
        preview,
        expiresAt: Date.now() + 120_000
      })}\n\n`;
    })
  ].join('');
}

/** B5b：决策询问 SSE；卡片展示推荐项与自由输入 */
export function questionStream(): string {
  return [
    'event: session_id\ndata: 1\n\n',
    'event: run_id\ndata: 103\n\n',
    'event: turn_id\ndata: turn-question\n\n',
    `event: content\ndata: ${JSON.stringify({ text: '这一步需要你确认方向。' })}\n\n`,
    `event: user_question\ndata: ${JSON.stringify({
      runId: 103,
      questionId: 'scope',
      header: '改动范围',
      question: '这次改接口还是加一层包装？',
      multiSelect: false,
      options: [
        { label: '改接口定义', description: '同步更新所有调用方', recommended: true },
        { label: '加 wrapper', description: '不侵入现有接口' }
      ]
    })}\n\n`
  ].join('');
}

/** 带 usage 事件的 SSE：用于回答底部上下文/缓存用量与视觉基线 */
export function usageStream(
  usage: Record<string, number> = {
    promptTokens: 12400,
    completionTokens: 1200,
    totalTokens: 13600,
    cacheReadTokens: 9800,
    lastPromptTokens: 12400,
    round: 1,
    maxRounds: 30
  }
): string {
  return [
    'event: session_id\ndata: 1\n\n',
    'event: run_id\ndata: 101\n\n',
    'event: turn_id\ndata: turn-usage\n\n',
    `event: content\ndata: ${JSON.stringify({ text: '已完成修改。' })}\n\n`,
    `event: usage\ndata: ${JSON.stringify(usage)}\n\n`,
    'event: done\ndata: {}\n\n'
  ].join('');
}

/** 带 trace.usage 的历史消息：打开会话后回答底部用量能直接读取 */
export function historyWithUsage(
  usage: Record<string, number> = {
    promptTokens: 12400,
    completionTokens: 1200,
    totalTokens: 13600,
    cacheReadTokens: 9800,
    lastPromptTokens: 12400
  }
): unknown[] {
  return [
    { id: 101, role: 'USER', content: '完成修改', createTime: '2026-12-31T10:00:00' },
    {
      id: 102,
      role: 'ASSISTANT',
      content: '已完成修改。',
      trace: JSON.stringify({ usage }),
      createTime: '2026-12-31T10:00:10'
    }
  ];
}

function patchChangeStatus(view: ChangeSetView | null, id: number, status: 'ACCEPTED' | 'REVERTED'): ChangeSetView | null {
  if (!view) return view;
  const changes = view.changes.map((c) => (c.id === id ? { ...c, status } : c));
  return { ...view, changes };
}

export async function mockApi(page: Page, options: ApiMockOptions = {}): Promise<void> {
  if (options.seedToken !== false) {
    await page.addInitScript((token) => {
      localStorage.setItem('token', token);
      localStorage.setItem('username', 'e2e');
    }, E2E_TOKEN);
  }

  let changeSet = options.changeSet ?? null;
  let streamAttempt = 0;
  let gitSummaryRequests = 0;
  const runEventPolls: Record<number, number> = {};
  // 一旦前端按 runId 拉过运行事件，就认为后端已把完整回答落库
  let runEventsFetched = false;

  const meta = {
    mode: 'DESKTOP',
    version: 'e2e',
    authMode: 'LOCAL_SINGLE_USER',
    capabilities: ['CHAT', 'LOCAL_WORKSPACE', 'COMMAND_EXEC', 'GIT', 'MCP_READ', 'MCP_WRITE', 'LSP', 'APPROVAL'],
    download: { enabled: false, latestVersion: null }
  };

  await page.route('**/api/**', async (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const path = url.pathname;
    const method = request.method();

    // 只拦截后端接口，避免误伤 /src/api/*.ts 等前端模块请求
    if (!path.startsWith('/api/')) return route.continue();

    if (path === '/api/meta') {
      return route.fulfill({ json: meta });
    }
    if (path === '/api/health') {
      return route.fulfill({ json: ok({ status: 'UP' }) });
    }
    if (path === '/api/desktop/token' || path === '/api/auth/local-token') {
      return route.fulfill({ json: ok({ token: E2E_TOKEN }) });
    }
    if (path === '/api/projects' && method === 'GET') {
      return route.fulfill({ json: ok(options.projects ?? [E2E_PROJECT]) });
    }
    if (/^\/api\/projects\/\d+$/.test(path)) {
      const id = Number(path.split('/')[3]);
      const project = (options.projects ?? [E2E_PROJECT]).find((p) => p.id === id) ?? E2E_PROJECT;
      return route.fulfill({ json: ok(project) });
    }
    // B6b：标题栏只读 Git 摘要
    const gitSummaryMatch = path.match(/^\/api\/projects\/(\d+)\/workspace\/git-summary$/);
    if (gitSummaryMatch && method === 'GET') {
      gitSummaryRequests += 1;
      const projectId = Number(gitSummaryMatch[1]);
      const configured = options.gitSummary;
      if (configured === 'not-found') {
        return route.fulfill({ status: 404, json: { code: 404, message: 'Not Found', data: null } });
      }
      const summary =
        typeof configured === 'function'
          ? configured(gitSummaryRequests, projectId)
          : configured === undefined
            ? E2E_GIT_SUMMARY
            : configured;
      if (summary === null) {
        return route.fulfill({ json: ok({ isGitRepo: false, branch: null, dirtyCount: 0 }) });
      }
      return route.fulfill({ json: ok(summary) });
    }
    // 工作台文件标签打开时读取文件内容；返回一段文本避免编辑器拿到 null
    if (/^\/api\/projects\/\d+\/workspace\/file$/.test(path) && method === 'GET') {
      return route.fulfill({ json: ok('const demo = 1;\n') });
    }
    // 资源管理器文件树：返回最小多级目录，保证 V5 基线场景有可展开内容
    if (/^\/api\/projects\/\d+\/workspace\/files$/.test(path) && method === 'GET') {
      const dir = url.searchParams.get('path') ?? '';
      const now = Date.now();
      const file = (name: string, relativePath: string, size = 128, isDirectory = false) => ({
        name,
        isDirectory,
        size,
        modifiedTime: now,
        relativePath
      });
      const tree: Record<string, unknown[]> = {
        '': [file('src', 'src', 0, true), file('README.md', 'README.md', 256)],
        src: [file('components', 'src/components', 0, true), file('App.vue', 'src/App.vue', 512)],
        'src/components': [file('HelloWorld.vue', 'src/components/HelloWorld.vue', 256)]
      };
      return route.fulfill({ json: ok(tree[dir] ?? []) });
    }
    if (path === '/api/settings/defaults') {
      return route.fulfill({ json: ok({ model: 'e2e-model', reasoningEffort: 'AUTO', permission: 'AUTO' }) });
    }
    if (path === '/api/settings/models') {
      return route.fulfill({
        json: ok([{ id: 'e2e-model', name: 'e2e-model', provider: 'DEEPSEEK', available: true, contextWindowTokens: 128000 }])
      });
    }
    if (path === '/api/settings/providers' && method === 'GET') {
      return route.fulfill({
        json: ok([
          {
            provider: 'DEEPSEEK',
            chatBaseUrl: 'https://api.deepseek.com/v1',
            modelsUrl: 'https://api.deepseek.com/v1/models',
            chatCompatible: true
          }
        ])
      });
    }
    if (path === '/api/settings/web-search' && method === 'GET') {
      return route.fulfill({ json: ok({ enabled: true, keyConfigured: true, ready: true }) });
    }
    if (path === '/api/settings/command') {
      const current = options.commandSettings ?? defaultCommandSettings;
      if (method === 'PUT') {
        if (options.commandSaveError) {
          return route.fulfill({
            status: 400,
            json: { code: 400, message: options.commandSaveError, data: null }
          });
        }
        const body = (request.postDataJSON() ?? {}) as { allow?: string; deny?: string };
        return route.fulfill({
          json: ok({ ...current, allow: body.allow ?? current.allow, deny: body.deny ?? current.deny })
        });
      }
      return route.fulfill({ json: ok(current) });
    }
    if (path === '/api/keys' && method === 'GET') {
      return route.fulfill({
        json: ok([
          {
            id: 1,
            provider: 'DEEPSEEK',
            alias: '默认 DeepSeek',
            baseUrl: '',
            customModels: 'deepseek-custom-1,deepseek-custom-2',
            createTime: '2026-12-20T10:00:00'
          }
        ])
      });
    }
    // 设置页 V7–V13 基线：规则文件 / MCP / LSP 至少各 1 条记录
    if (path === '/api/agent/rules/global-files' && method === 'GET') {
      const content = '# 全局指令\n\n- 回答保持简洁，先给结论。\n- 修改代码后说明验证方式。\n';
      return route.fulfill({
        json: ok([
          { name: 'global.md', path: 'D:\\e2e-data\\rules\\global.md', content, chars: content.length }
        ])
      });
    }
    if (path === '/api/agent/rules/project-files' && method === 'GET') {
      const content = '# 项目约定\n\n- 前端使用 Vue 3 + TypeScript。\n- 提交前运行构建与测试。\n';
      return route.fulfill({
        json: ok({
          workspacePath: E2E_PROJECT.workspacePath,
          files: [
            { name: 'AGENTS.md', path: 'D:\\e2e-workspace\\AGENTS.md', content, chars: content.length }
          ]
        })
      });
    }
    if (path === '/api/mcp/status' && method === 'GET') {
      return route.fulfill({
        json: ok({
          enabled: true,
          servers: {
            filesystem: {
              status: 'UP',
              consecutiveFailures: 0,
              lastCheckAt: '2026-12-28T10:00:00',
              lastSuccessAt: '2026-12-28T10:00:00'
            }
          },
          timestamp: '2026-12-28T10:00:00'
        })
      });
    }
    if (path === '/api/mcp/servers' && method === 'GET') {
      return route.fulfill({
        json: ok([
          {
            id: 1,
            name: 'filesystem',
            command: 'npx',
            args: ['-y', '@modelcontextprotocol/server-filesystem', '.'],
            envKeys: ['API_TOKEN'],
            enabled: true,
            connected: true,
            toolCount: 3
          }
        ])
      });
    }
    if (path === '/api/settings/lsp' && method === 'GET') {
      return route.fulfill({
        json: ok({
          dataDir: 'D:\\e2e-data\\lsp',
          node: {
            available: true,
            path: 'C:\\Program Files\\nodejs\\node.exe',
            version: 'v22.11.0',
            source: 'SYSTEM',
            error: null
          },
          servers: [
            {
              id: 'typescript',
              displayName: 'TypeScript',
              languages: ['TypeScript', 'JavaScript'],
              extensions: ['.ts', '.tsx', '.js', '.jsx'],
              status: 'DETECTED',
              statusLabel: '已探测',
              source: 'SYSTEM',
              sourceLabel: '系统安装',
              version: '5.0.0',
              path: 'C:\\Users\\e2e\\AppData\\Roaming\\npm\\tsc',
              command: ['typescript-language-server', '--stdio'],
              error: null,
              enabled: true,
              installed: true,
              installedVersion: '5.0.0',
              targetVersion: '5.0.0',
              updateAvailable: false,
              installSupported: false,
              runtimeNote: '使用系统 Node.js',
              runtimeAvailable: true,
              officialSource: 'https://github.com/typescript-language-server/typescript-language-server',
              installHint: '',
              override: { command: '', args: [], extensions: ['.ts'] },
              job: null
            }
          ]
        })
      });
    }
    if (path === '/api/agent/metrics/experience' && method === 'GET') {
      return route.fulfill({
        json: ok(options.experienceMetrics ?? {
          generatedAt: '2026-11-14T12:00:00Z',
          windowRuns: 0,
          firstToken: { p95Ms: null, sampleCount: 0 },
          tool: { failureRate: null, totalCount: 0, failedCount: 0, scope: 'PROCESS' },
          approval: { averageWaitMs: null, sampleCount: 0, byEntry: [] },
          tokens: { averageTotalTokens: null, totalTokens: 0, sampleCount: 0 }
        })
      });
    }
    if (path === '/api/agent/sessions' && method === 'GET') {
      return route.fulfill({ json: ok(options.sessions ?? []) });
    }
    // A1-09：会话统计（追踪面板的 Token 卡片与缓存命中）
    if (/^\/api\/agent\/sessions\/\d+\/stats$/.test(path) && method === 'GET') {
      return route.fulfill({ json: ok(options.sessionStats ?? null) });
    }
    // P5-10-2：会话内审批历史
    const approvalsPath = path.match(/^\/api\/agent\/sessions\/(\d+)\/approvals$/);
    if (approvalsPath && method === 'GET') {
      return route.fulfill({ json: ok(options.approvalHistory?.[Number(approvalsPath[1])] ?? []) });
    }
    if (/^\/api\/agent\/sessions\/\d+\/messages$/.test(path)) {
      const sessionId = Number(path.split('/')[4]);
      const history =
        (runEventsFetched && options.messagesAfterRecovery?.[sessionId]) ||
        options.messages?.[sessionId] ||
        [];
      return route.fulfill({ json: ok(history) });
    }
    if (/^\/api\/projects\/\d+\/architecture\/file-chain$/.test(path)) {
      return route.fulfill({
        json: ok({
          file: url.searchParams.get('file') ?? '',
          type: null,
          typeName: null,
          mode: 'none',
          nodes: [],
          edges: [],
          truncated: false,
          stats: { methods: 0, visited: 0, boundaryHits: 0, unresolvedCalls: 0, version: 'e2e' },
          unmatchedRoutes: 0
        })
      });
    }
    if (path === '/api/agent/runs/running') {
      return route.fulfill({ json: ok(options.runningRuns ?? []) });
    }
    if (/^\/api\/agent\/runs\/\d+\/events$/.test(path)) {
      runEventsFetched = true;
      const runId = Number(path.split('/')[4]);
      runEventPolls[runId] = (runEventPolls[runId] ?? 0) + 1;
      const entry = options.runEvents?.[runId];
      const snapshot =
        typeof entry === 'function'
          ? entry(runEventPolls[runId])
          : (entry ?? { runId, state: 'SUCCEEDED', events: [] });
      return route.fulfill({ json: ok(snapshot) });
    }
    if (path === '/api/agent/chat/stream') {
      streamAttempt += 1;
      if (options.streamDelayMs) {
        await new Promise((resolve) => setTimeout(resolve, options.streamDelayMs));
      }
      const body = options.stream;
      const text =
        typeof body === 'function'
          ? body({}, streamAttempt)
          : typeof body === 'string'
            ? body
            : defaultStream();
      try {
        return await route.fulfill({
          status: 200,
          headers: { 'content-type': 'text/event-stream', 'cache-control': 'no-cache' },
          body: text
        });
      } catch {
        // 前端主动 abort（停止生成）后请求已断开，忽略
        return;
      }
    }
    if (path === '/api/agent/chat/stop') {
      return route.fulfill({ json: ok(null) });
    }
    // P5-10-2：批量允许必须排在单条审批路由之前
    if (path === '/api/agent/approvals/batch' && method === 'POST') {
      const body = request.postDataJSON() as { approvalIds?: string[] };
      return route.fulfill({
        json: ok({
          batchId: options.batchId ?? 'bt-e2e',
          resolvedIds: options.batchResolvedIds ?? body.approvalIds ?? []
        })
      });
    }
    if (/^\/api\/agent\/approvals\//.test(path)) {
      return route.fulfill({ json: ok(null) });
    }
    if (path === '/api/file-wal/pending' && method === 'GET') {
      return route.fulfill({ json: options.fileWalPending ?? [] });
    }
    const walResolveMatch = path.match(/^\/api\/file-wal\/([^/]+)\/resolve$/);
    if (walResolveMatch && method === 'POST') {
      const id = decodeURIComponent(walResolveMatch[1]);
      const action = url.searchParams.get('action') ?? '';
      const result = options.fileWalResolve
        ? options.fileWalResolve(id, action, url)
        : {
            ok: true,
            action,
            id,
            status:
              action === 'ROLLBACK' ? 'ROLLED_BACK' : action === 'CONTINUE' ? 'CONTINUED' : 'IGNORED',
            message: '已处理'
          };
      return route.fulfill({ json: result });
    }
    if (path === '/api/file-changes' && method === 'GET') {
      return route.fulfill({ json: options.pendingChanges ?? [] });
    }
    if (path === '/api/file-changes/changeset') {
      return route.fulfill({ json: changeSet });
    }
    if (path === '/api/file-changes/accept-all') {
      if (options.changeSetAfterChange !== undefined) changeSet = options.changeSetAfterChange;
      else if (changeSet) {
        changeSet = { ...changeSet, changes: changeSet.changes.map((c) => ({ ...c, status: 'ACCEPTED' as const })) };
      }
      // 这两个接口返回结构化结果而不是统一响应包装
      return route.fulfill({ json: { ok: true, count: 1 } });
    }
    const acceptOneMatch = path.match(/^\/api\/file-changes\/(\d+)\/accept$/);
    if (acceptOneMatch && method === 'POST') {
      if (options.changeSetAfterChange !== undefined) changeSet = options.changeSetAfterChange;
      else changeSet = patchChangeStatus(changeSet, Number(acceptOneMatch[1]), 'ACCEPTED');
      return route.fulfill({ json: { ok: true, count: 1 } });
    }
    if (path === '/api/file-changes/revert-session') {
      if (options.changeSetAfterChange !== undefined) changeSet = options.changeSetAfterChange;
      return route.fulfill({
        json:
          options.revertResult ?? { ok: true, count: 1, failed: 0, skippedAccepted: 0, conflicts: [] }
      });
    }
    const revertOneMatch = path.match(/^\/api\/file-changes\/(\d+)\/revert$/);
    if (revertOneMatch && method === 'POST') {
      if (options.changeSetAfterChange !== undefined) changeSet = options.changeSetAfterChange;
      else changeSet = patchChangeStatus(changeSet, Number(revertOneMatch[1]), 'REVERTED');
      return route.fulfill({ json: { ok: true, count: 1, failed: 0, skippedAccepted: 0, conflicts: [] } });
    }
    if (path === '/api/file-changes/revert-run' || path === '/api/file-changes/revert-all') {
      return route.fulfill({
        json: options.revertResult ?? { ok: true, count: 1, failed: 0, skippedAccepted: 0, conflicts: [] }
      });
    }

    return route.fulfill({ json: ok(null) });
  });
}