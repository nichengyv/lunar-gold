import http, { unwrap } from './http';
import type { ApiResponse } from '../types/api';

export type BriefKind = 'file' | 'directory' | 'url';

/** 一张定向简报卡片：后端只在内存里保存它的短上下文，与项目会话隔离 */
export interface BriefCard {
  cardId: string;
  target: string;
  kind: BriefKind;
  brief: string;
  /** 落盘后的工作区相对路径，右侧工作台按普通文件打开 */
  filePath: string;
}

export interface BriefAnswer {
  answer: string;
}

/**
 * 生成简报卡片。
 * 模型整理素材可能需要更久，这里单独放宽超时（默认 30s 容易在长文件上被掐断）。
 */
export function createProjectBrief(projectId: number, target: string): Promise<BriefCard> {
  return http
    .post<never, ApiResponse<BriefCard>>(
      `/api/projects/${projectId}/brief`,
      { target },
      { timeout: 120000 }
    )
    .then(unwrap);
}

/** 在卡片内追问技术细节 */
export function askProjectBrief(
  projectId: number,
  cardId: string,
  question: string
): Promise<BriefAnswer> {
  return http
    .post<never, ApiResponse<BriefAnswer>>(
      `/api/projects/${projectId}/brief/${encodeURIComponent(cardId)}/ask`,
      { question },
      { timeout: 120000 }
    )
    .then(unwrap);
}

/** 关闭卡片时释放后端内存状态（失败不影响界面） */
export function releaseProjectBrief(projectId: number, cardId: string): Promise<unknown> {
  return http
    .delete<never, ApiResponse<unknown>>(
      `/api/projects/${projectId}/brief/${encodeURIComponent(cardId)}`
    )
    .then(unwrap);
}
