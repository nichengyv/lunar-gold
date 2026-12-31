import type { UiMessage } from '../types/api';

/** 毫秒格式化：<1s 显示 ms，>=1s 显示秒 */
export function fmtMs(ms: number | undefined): string {
  if (!ms || ms <= 0) return '0ms';
  if (ms < 1000) return ms + 'ms';
  if (ms < 60000) return (ms / 1000).toFixed(1) + 's';
  return Math.floor(ms / 60000) + 'm' + Math.floor((ms % 60000) / 1000) + 's';
}

export function resolveSessionTitle(title: string | undefined, sessionId: number): string {
  return title?.trim() || `会话-${sessionId}`;
}

export function buildSessionMarkdown(
  title: string | undefined,
  messages: UiMessage[],
  now: Date = new Date(),
  sessionId?: number
): string {
  const safeTitle = title?.trim() || `会话-${sessionId ?? ''}`;

  // 只导出有实际内容的气泡（跳过 hint、空 content 的）
  const rounds: { q: string; a: string; thinking?: string; tools?: string; changes?: string; duration?: string }[] = [];
  let curQ = '';

  for (const m of messages) {
    if (m.role === 'hint') continue;
    if (m.role === 'user') {
      curQ = (m.content || '').trim();
    } else if (m.role === 'assistant') {
      const answer = (m.content || '').trim();
      if (!curQ && !answer) continue;
      const round: typeof rounds[0] = {
        q: curQ || '（无问题）',
        a: answer || (m.failed ? '❌ 本轮失败：' + (m.errorText || '') : '（未生成内容）')
      };

      if (m.thinking?.trim()) round.thinking = m.thinking.trim();
      if (m.tools?.length) {
        round.tools = m.tools
          .map((t) => {
            const icon = t.status === 'success' ? '✓' : t.status === 'error' ? '✗' : '…';
            const cost = t.costMs ? ` (${fmtMs(t.costMs)})` : '';
            return `- ${icon} ${t.name}${cost}`;
          })
          .join('\n');
      }
      if (m.changes?.length) {
        round.changes = m.changes
          .map((c) => `- \`${c.path}\`  +${c.additions} -${c.deletions}`)
          .join('\n');
      }
      if (m.durationMs) round.duration = fmtMs(m.durationMs);

      rounds.push(round);
      curQ = '';
    }
  }

  const header = [
    `# ${safeTitle}`,
    '',
    `> 导出时间：${now.toLocaleString()} | 共 ${rounds.length} 轮问答`,
    '',
    '---',
    ''
  ].join('\n');

  const body = rounds
    .map((r, i) => {
      const parts: string[] = [
        `## 第 ${i + 1} 轮${r.duration ? ` · ${r.duration}` : ''}`,
        '',
        '### 用户',
        '',
        r.q,
        '',
        '### 助手',
        '',
        r.a || '_（本轮未完成）_'
      ];
      if (r.thinking) {
        parts.push('', '<details>', '<summary>思考过程</summary>', '', r.thinking, '', '</details>');
      }
      if (r.tools) {
        parts.push('', '<details>', '<summary>工具调用</summary>', '', r.tools, '', '</details>');
      }
      if (r.changes) {
        parts.push('', '<details>', '<summary>文件变更</summary>', '', r.changes, '', '</details>');
      }
      parts.push('', '---', '');
      return parts.join('\n');
    })
    .join('\n');

  return header + body;
}

export function exportFileName(title: string | undefined, now: Date = new Date()): string {
  const safeTitle = (title?.trim() || '会话').replace(/[\\/:*?"<>|]/g, '_').slice(0, 40);
  return `${safeTitle}-${now.getFullYear()}${String(now.getMonth() + 1).padStart(2, '0')}${String(now.getDate()).padStart(2, '0')}.md`;
}

export function downloadMarkdown(name: string, md: string): void {
  const blob = new Blob([md], { type: 'text/markdown;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = name;
  document.body.appendChild(a);
  a.click();
  document.body.removeChild(a);
  URL.revokeObjectURL(url);
}
