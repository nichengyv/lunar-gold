import { defineStore } from 'pinia';
import * as briefApi from '../api/projectBrief';
import type { BriefCard } from '../api/projectBrief';
import { useChatStore } from './chat';

function errorText(e: unknown): string {
  return e instanceof Error ? e.message : String(e);
}

/**
 * 定向简报：卡片短上下文由后端保存在内存里（带 TTL），这里接管 cardId / filePath 与生命周期。
 * 简报正文落盘为工作区 md 文件，统一交给右侧工作台按普通文件打开，这里不重复渲染正文。
 */
export const useBriefStore = defineStore('brief', {
  state: () => ({
    /** 生成卡片时所属工作区：切换工作区后释放仍打向原工作区，避免打错项目 */
    projectId: null as number | null,
    card: null as BriefCard | null,
    generating: false,
    asking: false,
    error: ''
  }),

  actions: {
    /** 生成定向简报：目标可为工作区文件/目录路径或 https 链接；成功后交给右侧工作台打开 */
    async generate(projectId: number, target: string): Promise<BriefCard | null> {
      const trimmed = target.trim();
      if (!projectId || !trimmed || this.generating) return null;
      this.release();
      this.generating = true;
      this.error = '';
      try {
        const card = await briefApi.createProjectBrief(projectId, trimmed);
        this.projectId = projectId;
        this.card = card;
        // 简报是普通 md 文件：交给右侧工作台，不在这里再渲染一遍正文
        useChatStore().openFile(card.filePath);
        return card;
      } catch (e) {
        this.error = errorText(e);
        return null;
      } finally {
        this.generating = false;
      }
    },

    /** 对当前简报追问：回答会追加进同一份 md，完成后通知工作台重新读取 */
    async ask(question: string): Promise<boolean> {
      const card = this.card;
      const projectId = this.projectId;
      const trimmed = question.trim();
      if (!card || projectId == null || !trimmed || this.asking) return false;
      this.asking = true;
      this.error = '';
      try {
        await briefApi.askProjectBrief(projectId, card.cardId, trimmed);
        useChatStore().reloadFile(card.filePath);
        return true;
      } catch (e) {
        this.error = errorText(e);
        return false;
      } finally {
        this.asking = false;
      }
    },

    /** 结束当前简报：释放后端短上下文（失败不影响界面，后端另有 TTL 兜底） */
    release() {
      const card = this.card;
      const projectId = this.projectId;
      this.card = null;
      this.projectId = null;
      this.error = '';
      if (card && projectId != null) {
        void briefApi.releaseProjectBrief(projectId, card.cardId).catch(() => {});
      }
    }
  }
});
