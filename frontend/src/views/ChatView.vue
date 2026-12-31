<template>
  <div class="page active chat-page">
    <div class="chat-layout">
      <div class="chat-body">
        <div ref="mainEl" class="chat-main">
          <FileWalRecoveryBanner v-if="hasLocalWorkspace" />
          <!-- 缩略导航以消息区为定位基准：固定在消息区右侧，不随输入栏变高而移动 -->
          <div class="messages-zone">
          <div ref="messagesEl" class="messages" :class="{ 'is-virtual': virtualEnabled }" @scroll="onScroll">
            <!-- P5-09：会话切换时先出骨架屏，避免旧会话内容直接跳到新内容 -->
            <SkeletonMessage v-if="chat.messagesLoading" :rows="3" />
            <!-- P5-09：历史加载失败时给出可读原因与重试，而不是空白消息区 -->
            <ErrorState
              v-else-if="chat.loadError"
              title="会话加载失败"
              :message="chat.loadError"
              code="SESSION_LOAD_FAILED"
              exportable
              @retry="chat.reloadCurrentSession()"
              @export-diagnostics="exportDiagnostics"
            />
            <!-- 空态：保留金月标识；未打开项目时引导选文件夹，已打开时给出仓库感知的任务提示 -->
            <div v-else-if="chat.messages.length === 0" class="chat-empty">
              <span class="chat-empty-mark" aria-hidden="true"><Icon name="logo" :size="46" /></span>
              <template v-if="hasLocalWorkspace && !hasOpenedProject">
                <p class="chat-empty-title">还没有打开项目文件夹</p>
                <p class="chat-empty-desc">选择一个项目文件夹，金月就能读取代码、修改文件并运行验证。</p>
                <button
                  class="chat-empty-cta"
                  :disabled="pickingProject"
                  @click="openProjectFolder"
                >
                  <Icon name="folder" :size="15" />
                  {{ pickingProject ? '等待选择…' : '打开项目文件夹' }}
                </button>
              </template>
              <template v-else>
                <p class="chat-empty-title">在「{{ currentWorkspaceName }}」里做什么？</p>
                <div
                  v-if="repoHints.length"
                  class="chat-empty-hints"
                  role="list"
                  aria-label="可以这样开始"
                >
                  <button
                    v-for="hint in repoHints"
                    :key="hint"
                    class="chat-empty-hint"
                    role="listitem"
                    :title="`填入输入框：${hint}`"
                    @click="fillHint(hint)"
                  >{{ hint }}</button>
                </div>
              </template>
              <button
                v-if="modelsLoaded && modelOptions.length === 0"
                class="chat-empty-config"
                @click="goConfigureModel"
              >
                还没有配置模型服务，去配置 →
              </button>
            </div>
            <!-- data-msg-id 供全文搜索定位：点击侧栏「正文命中」后滚动到具体那一条 -->
            <template v-else>
              <!-- P5-11-3：超过 200 条只渲染可视窗口，上下用占位撑起真实滚动高度；
                   占位与相邻消息之间仍有一份 flex gap，所以高度里扣掉一个 gap -->
              <div
                v-if="virtualEnabled && virtualRange.topPad > 0"
                class="virtual-pad"
                aria-hidden="true"
                :style="{ height: Math.max(0, virtualRange.topPad - MESSAGE_GAP) + 'px' }"
              ></div>
              <ChatMessage
                v-for="m in visibleMessages"
                :key="m.id"
                :ref="(el) => registerMessageEl(m.id, el)"
                :msg="m"
                :failed-reply="failedReplyFor(m)"
                :data-msg-id="m.id"
                @open-change="openChangeFromMessage"
              />
              <div
                v-if="virtualEnabled && virtualRange.bottomPad > 0"
                class="virtual-pad"
                aria-hidden="true"
                :style="{ height: Math.max(0, virtualRange.bottomPad - MESSAGE_GAP) + 'px' }"
              ></div>
            </template>
          </div>

          <!-- 会话缩略导航：右侧每轮一个月相。当前视口那轮为满月，越往上越亏、越往下越缺；
               最多同时 7 个轨道，当前是最新一轮时下方没有下弦月 -->
          <div v-if="turns.length > 1" class="turn-minimap">
            <button
              v-for="(t, i) in visibleTurns"
              :key="t.id"
              class="turn-tick"
              :class="{ active: activeTurnId === t.id, hovered: hoverTurnId === t.id }"
              :aria-label="`跳到第 ${visibleStart + i + 1} 轮问答`"
              :aria-current="activeTurnId === t.id ? 'true' : undefined"
              @mouseenter="hoverTurnId = t.id"
              @mouseleave="hoverTurnId = null"
              @click="jumpToTurn(t.id)"
            ><span class="moon" :class="moonPhase(visibleStart + i)"></span></button>
            <div v-if="hoveredTurn && hoveredIndex >= 0" class="turn-tip" :style="{ '--tip-top': tipTop }">
              <div class="turn-tip-q">{{ questionText(hoveredTurn.question) }}</div>
              <div class="turn-tip-a">{{ answerExcerpt(hoveredTurn.answer) }}</div>
            </div>
          </div>
          </div>

          <!-- 回到底部：离开底部时出现在输入区右上方，点一下平滑拉回最新消息 -->
          <button
            v-if="showScrollBottom"
            class="scroll-bottom-btn"
            title="回到最新消息"
            aria-label="回到最新消息"
            @click="scrollToBottom"
          >
            <Icon name="arrow-down" :size="16" />
          </button>

          <!-- 第六十八批 A2 / P5-12-4：危险工具审批卡片常驻输入区上方；多项时按队列展示并给计数 -->
          <div
            v-if="hasApproval && activeApprovals.length"
            ref="approvalZoneEl"
            class="approval-queue"
            role="region"
            aria-label="待审批队列"
            :class="{ 'is-flashing': approvalFlash }"
            :title="activeApprovals.length > 1 ? 'J/K 切换 · A 允许 / D 拒绝' : undefined"
          >
            <div v-if="activeApprovals.length > 1" class="approval-queue-head">
              <Icon name="shield" :size="12" class="approval-queue-shield" />
              <span>待审批 {{ activeApprovals.length }} 项</span>
              <button
                v-if="batchableApprovals.length >= 2"
                class="approval-batch-btn"
                title="只批量允许写/编辑文件，命令与删除仍需逐条确认"
                @click="approveLowRiskBatch"
              >
                允许全部低风险（{{ batchableApprovals.length }}）
              </button>
            </div>
            <div class="approval-queue-body">
              <ApprovalCard
                v-for="a in activeApprovals"
                :key="a.approvalId"
                :approval="a"
                :data-approval-id="a.approvalId"
                :shortcut-active="a.approvalId === selectedApprovalId"
                :selected="activeApprovals.length > 1 && a.approvalId === selectedApprovalId"
                @select="selectApproval(a.approvalId)"
              />
            </div>
          </div>

          <!-- P7-06：agent 执行中决策询问卡片 -->
          <AskUserCard v-if="chat.pendingUserQuestion" :question="chat.pendingUserQuestion" />

          <!-- P5-10：断线续传状态条：只在重连 / 已恢复 / 中断时需要提示 -->
          <div v-if="streamNotice" class="stream-status" :class="'is-' + chat.streamStatus">
            <span class="stream-status-dot"></span>
            <span class="stream-status-text">{{ streamNotice }}</span>
            <button
              v-if="chat.streamStatus === 'interrupted'"
              class="stream-status-btn"
              @click="chat.reloadCurrentSession()"
            >
              重新加载
            </button>
          </div>

          <div class="composer-area">
            <!-- 待审查入口固定在底部；桌宠只携带输入气泡移动 -->
            <div ref="reviewDockEl" class="review-dock">
              <PendingChangesCard v-if="hasLocalWorkspace" />
            </div>
          </div>

          <!-- 桌宠输入区：应用内自由拖动，拖动时气泡收起、松手展开 -->
          <ComposerFace
            class="pet-dock"
            :style="petStyle"
            :expanded="composerExpanded"
            :state="petState"
            :dragging="petDragging"
            @toggle="onPetToggle"
            @pointerdown="onPetPointerDown"
          />
          <div
            v-if="composerExpanded && !petDragging"
            id="chat-composer-bubble"
            ref="bubbleEl"
            class="composer-bubble"
            :class="bubbleLayout.cls"
            :style="bubbleStyle"
          >
            <button
              v-if="resizeCorner"
              type="button"
              class="composer-resize-grip"
              :class="`is-${resizeCorner}`"
              tabindex="-1"
              title="拖动调整气泡大小，双击恢复默认"
              aria-label="拖动调整输入气泡大小，双击恢复默认"
              @pointerdown.stop="onBubbleResizeStart"
              @dblclick.stop="onBubbleResizeReset"
              @click.stop
            ></button>
            <!-- 上排：textarea + 右侧紧凑按钮 -->
            <div class="input-bar-row-top">
              <div
                class="input-wrapper"
                @dragenter="onDragEnter"
                @dragover="onDragOver"
                @dragleave="onDragLeave"
                @drop="onDrop"
              >
                <div v-if="chat.pendingChips.length" class="attachment-list">
                  <div
                    v-for="chip in chat.pendingChips"
                    :key="chip.key"
                    class="attachment-chip"
                    :class="{ uploading: chip.status === 'uploading', error: chip.status === 'error' }"
                  >
                    <img v-if="chip.previewUrl" :src="chip.previewUrl" class="chip-thumb" :alt="chip.fileName">
                    <span v-else class="chip-file"><Icon name="file" :size="13" /> {{ chip.fileName }}</span>
                    <span v-if="chip.previewUrl" class="chip-name">{{ chip.fileName }}</span>
                    <span class="remove" title="移除" @click="removeChip(chip.key)">×</span>
                  </div>
                </div>
                <!-- @ 引用：文件插入相对路径（Agent 用 read_file 自读），会话插入 @会话:《标题》作背景 -->
                <div v-if="mentionOpen" class="pop-palette">
                  <div class="pop-head">
                    <Icon name="search" :size="13" />
                    <span>引用文件或会话</span>
                    <span class="pop-tip">↑↓ 选择 · Enter 插入 · Esc 关闭</span>
                  </div>
                  <button
                    v-for="(m, i) in mentionItems"
                    :key="m.key"
                    class="pop-item"
                    :class="{ active: i === mentionIndex }"
                    @mousedown.prevent="selectMention(m)"
                    @mouseenter="mentionIndex = i"
                  >
                    <span class="pop-icon">
                      <Icon :name="m.kind === 'session' ? 'clock' : 'file-text'" :size="14" />
                    </span>
                    <span class="mention-name">{{ m.name }}</span>
                    <span v-if="m.kind === 'session'" class="pop-tag">会话</span>
                    <span class="pop-desc">{{ m.desc }}</span>
                  </button>
                  <div v-if="!mentionItems.length" class="pop-empty">{{ mentionEmptyText }}</div>
                </div>
                <!-- 斜杠命令面板：输入 / 后浮在输入框上方，↑↓ 选择、Enter 执行、Esc 关闭 -->
                <div v-if="paletteVisible" class="pop-palette">
                  <div class="pop-head">
                    <Icon name="terminal" :size="13" />
                    <span>命令</span>
                    <span class="pop-tip">↑↓ 选择 · Enter 执行 · Esc 关闭</span>
                  </div>
                  <button
                    v-for="(c, i) in matchedCommands"
                    :key="c.name"
                    class="pop-item"
                    :class="{ active: i === paletteIndex }"
                    @mousedown.prevent="runCommandAt(i)"
                    @mouseenter="paletteIndex = i"
                  >
                    <span class="pop-icon"><Icon :name="c.icon" :size="14" /></span>
                    <span class="pop-name">/{{ c.name }}</span>
                    <span class="pop-desc">{{ c.hint }}</span>
                  </button>
                  <div v-if="matchedCommands.length === 0" class="pop-empty">没有匹配的命令</div>
                </div>
                <textarea
                  ref="inputEl"
                  v-model="inputText"
                  rows="1"
                  :placeholder="composerPlaceholder"
                  title="输入消息；/ 查看命令；@ 引用文件或会话"
                  @keydown="onKeydown"
                  @input="autoResize"
                  @click="onInputClick"
                  @blur="closeMention"
                ></textarea>
                <!-- 拖拽文件到输入框：整块高亮并提示松手，pointer-events 穿透避免打断拖拽事件 -->
                <div v-if="dragActive" class="drop-overlay" aria-hidden="true">
                  <Icon name="paperclip" :size="16" />
                  <span>松开即可上传文件（支持 txt / md / 图片）</span>
                </div>
              </div>
            </div>

            <!-- 下排：附件 / 模型 / 工作权限 / 发送 -->
            <div class="input-bar-row-bottom">
              <div class="input-bar-footer">
                <input
                  ref="fileEl"
                  type="file"
                  accept=".txt,.md,.jpg,.jpeg,.png,.gif,.bmp,.webp"
                  style="display: none"
                  @change="onFileChange"
                >
                <button
                  class="btn-attach btn-mini"
                  title="上传文件（支持 txt、md、jpg、jpeg、png、gif、bmp、webp）"
                  aria-label="上传文件"
                  @click="fileEl?.click()"
                >
                  <Icon name="plus" :size="13" />
                  <Icon name="chevron-down" class="pill-chevron" :size="10" />
                </button>
                <!-- 模型 -->
                <el-dropdown v-if="modelOptions.length" class="pill-dropdown model-picker" trigger="click" popper-class="model-picker-popper" @command="onModelChange">
                  <span class="chat-pill chat-pill-btn" :title="`切换对话模型：${chat.model}`">
                    <Icon name="cpu" :size="11" /> {{ chat.model }}
                    <Icon name="chevron-down" class="pill-chevron" :size="10" />
                  </span>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item v-for="m in modelOptions" :key="m.id" :command="m.id">
                        {{ m.id }}<template v-if="m.name && m.name !== m.id"> · {{ m.name }}</template>
                      </el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
                <router-link
                  v-else
                  :to="{ path: '/settings', query: { tab: 'models' } }"
                  class="chat-pill chat-pill-btn model-picker"
                  :class="{ 'needs-setup': modelsLoaded }"
                  title="尚未配置模型，前往 设置 → 模型服务 添加 API Key"
                >
                  <Icon name="cpu" :size="11" /> 配置模型
                  <Icon name="chevron-down" class="pill-chevron" :size="10" />
                </router-link>
                <!-- 推理强度选择器已移除（2026-12-17）：统一由后端默认 AUTO，不暴露给用户手动控制 -->
                <!-- 工作权限 -->
                <el-dropdown class="pill-dropdown" trigger="click" @command="onPermissionChange">
                  <span class="chat-pill chat-pill-btn" :title="`调整工作权限：${permissionLabel}`">
                    <Icon name="shield" :size="11" /> {{ permissionLabel }}
                    <Icon name="chevron-down" class="pill-chevron" :size="10" />
                  </span>
                  <template #dropdown>
                    <el-dropdown-menu>
                      <el-dropdown-item command="MANUAL">
                        <span class="permission-option">
                          <span class="permission-option-title">手动审批</span>
                          <span class="permission-option-desc">每次修改文件或执行命令前都要你确认</span>
                        </span>
                      </el-dropdown-item>
                      <el-dropdown-item command="AUTO">
                        <span class="permission-option">
                          <span class="permission-option-title">自动审批</span>
                          <span class="permission-option-desc">低风险修改与命令自动放行，高风险仍询问</span>
                        </span>
                      </el-dropdown-item>
                      <el-dropdown-item command="FULL">
                        <span class="permission-option">
                          <span class="permission-option-title">完全权限</span>
                          <span class="permission-option-desc">跳过全部审批，谨慎使用</span>
                        </span>
                      </el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
                <button v-if="chat.isProcessing" class="btn-stop btn-mini" title="停止" aria-label="停止生成" @click="chat.stopGenerating()">
                  <Icon name="stop" :size="11" />
                </button>
                <button v-else class="btn-send btn-mini" title="发送" aria-label="发送消息" @click="onSend">
                  <Icon name="send" :size="11" />
                </button>

              </div>
            </div>
          </div>
        </div>

      </div>
    </div>

    <!-- P5-10：流式内容播报用，视觉隐藏；读屏用户能听到「正在生成 / 已完成 / 已恢复」 -->
    <div class="sr-only" aria-live="polite">{{ liveAnnounce }}</div>

    <!-- P5-10：快捷键面板，Ctrl/Cmd + / 打开；P5-10-4 焦点限制在面板内，关闭后回到原处 -->
    <div v-if="shortcutsOpen" class="shortcuts-mask" @click.self="closeShortcuts">
      <div
        ref="shortcutsPanelEl"
        class="shortcuts-panel"
        role="dialog"
        aria-modal="true"
        aria-labelledby="shortcuts-title"
      >
        <div class="shortcuts-head">
          <span id="shortcuts-title">键盘快捷键</span>
          <button
            ref="shortcutsCloseEl"
            class="shortcuts-close"
            title="关闭"
            aria-label="关闭快捷键面板"
            @click="closeShortcuts"
          >×</button>
        </div>
        <div v-for="item in shortcutList" :key="item.label" class="shortcuts-row">
          <span class="shortcuts-label">{{ item.label }}</span>
          <span class="shortcuts-keys">
            <kbd v-for="k in item.keys" :key="k">{{ k }}</kbd>
          </span>
        </div>
      </div>
    </div>

    <!-- Agent 指令文件化：/rules 打开的会话规则面板（SESSION 规则存 DB，仅当前会话生效） -->
    <SessionRulesDialog
      v-model:visible="rulesDialogVisible"
      :session-id="chat.currentSessionId"
    />
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, reactive, ref, watch, type ComponentPublicInstance } from 'vue';
import { useRouter } from 'vue-router';
import { storeToRefs } from 'pinia';
import { ElMessage } from 'element-plus';
import { isBatchApprovable, useChatStore } from '../stores/chat';
import { confirmFullPermission } from '../utils/fullPermission';
import { useMetaStore } from '../stores/meta';
import { useProjectStore } from '../stores/project';
import * as workspaceApi from '../api/workspace';
import * as settingsApi from '../api/settings';
import type { UiMessage } from '../types/api';
import { createFrameThrottle } from '../utils/frameThrottle';
import { trapTabKey } from '../utils/focusTrap';
import { isReducedMotion } from '../utils/motion';
import { createExperienceDiagnosticsExport } from '../utils/experienceDiagnostics';
import { useVirtualMessages } from '../composables/useVirtualMessages';
import ChatMessage from '../components/ChatMessage.vue';
import SkeletonMessage from '../components/state/SkeletonMessage.vue';
import ErrorState from '../components/state/ErrorState.vue';
import PendingChangesCard from '../components/PendingChangesCard.vue';
import FileWalRecoveryBanner from '../components/FileWalRecoveryBanner.vue';
import ApprovalCard from '../components/ApprovalCard.vue';
import AskUserCard from '../components/AskUserCard.vue';
import SessionRulesDialog from '../components/SessionRulesDialog.vue';
import ComposerFace from '../components/ComposerFace.vue';
import Icon from '../components/Icon.vue';
import type { PermissionLevel } from '../types/chat';

/** P5-09：历史加载失败时也能直接带走诊断，不用先去设置页 */
function exportDiagnostics() {
  const content = JSON.stringify(createExperienceDiagnosticsExport(null), null, 2);
  const url = URL.createObjectURL(new Blob([content], { type: 'application/json' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = `experience-diagnostics-${new Date().toISOString().slice(0, 10)}.json`;
  document.body.appendChild(link);
  link.click();
  link.remove();
  URL.revokeObjectURL(url);
  ElMessage.success('诊断 JSON 已导出');
}

const chat = useChatStore();
const meta = useMetaStore();
const project = useProjectStore();
/** 文件变更、审查流与工作台里的本地文件只在桌面端可用 */
const hasLocalWorkspace = computed(() => meta.has('LOCAL_WORKSPACE'));
const hasApproval = computed(() => meta.has('APPROVAL'));
const inputText = ref('');
const messagesEl = ref<HTMLElement>();
const inputEl = ref<HTMLTextAreaElement>();
const fileEl = ref<HTMLInputElement>();
const composerExpanded = ref(true);

function focusComposer() {
  composerExpanded.value = true;
  void nextTick(() => {
    resizeInput();
    inputEl.value?.focus();
  });
}

function toggleComposer() {
  if (composerExpanded.value) {
    composerExpanded.value = false;
    return;
  }
  focusComposer();
}

// ——— 桌宠输入区：应用内自由拖动，拖动时收起、松手展开 ———
type PetState = 'idle' | 'running' | 'waiting' | 'done' | 'error';
const PET_SIZE = 48;
const PET_GAP = 12;
const PET_MARGIN = 8;
const PET_SIDE_GAP = 20;
const PET_BOTTOM_GAP = 10;
const BUBBLE_WIDTH = 320;
const BUBBLE_MIN_WIDTH = 220;
const BUBBLE_MIN_HEIGHT = 96;
const BUBBLE_SIZE_STORAGE = 'chat.bubbleSize';
const PET_POS_STORAGE = 'chat.petPosition';

const mainEl = ref<HTMLElement>();
const reviewDockEl = ref<HTMLElement>();
const bubbleEl = ref<HTMLElement>();
const mainSize = reactive({ width: 0, height: 0 });
/** 底部固定的待审查卡片在主区域坐标系里的位置，用于让输入气泡避让它 */
const reviewRect = reactive({ left: 0, top: 0, width: 0, height: 0 });
/** 输入气泡在主区域坐标系里的实际位置与尺寸，用于让气泡小尖尖始终指向桌宠 */
const bubbleBox = reactive({ left: 0, top: 0, width: 0, height: 0 });
let reviewResizeObserver: ResizeObserver | null = null;
let bubbleResizeObserver: ResizeObserver | null = null;
const petPos = ref<{ x: number; y: number } | null>(readStoredPetPos());
/** 用户手动拖拽后的气泡尺寸；未设置时宽度默认 320、高度随内容自适应 */
const bubbleSize = ref<{ width?: number; height?: number } | null>(readStoredBubbleSize());
const bubbleResizing = ref(false);
const petDragging = ref(false);
const petState = ref<PetState>('idle');
let petDoneTimer: number | undefined;
let mainResizeObserver: ResizeObserver | null = null;

function readStoredBubbleSize(): { width?: number; height?: number } | null {
  try {
    const raw = localStorage.getItem(BUBBLE_SIZE_STORAGE);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as { width?: unknown; height?: unknown };
    const size: { width?: number; height?: number } = {};
    if (typeof parsed.width === 'number' && Number.isFinite(parsed.width)) size.width = parsed.width;
    if (typeof parsed.height === 'number' && Number.isFinite(parsed.height)) size.height = parsed.height;
    return size.width != null || size.height != null ? size : null;
  } catch {
    // 本地存储损坏或被禁用时回到默认尺寸
  }
  return null;
}

function readStoredPetPos(): { x: number; y: number } | null {
  try {
    const raw = localStorage.getItem(PET_POS_STORAGE);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as { x?: unknown; y?: unknown };
    if (
      typeof parsed.x === 'number' && Number.isFinite(parsed.x)
      && typeof parsed.y === 'number' && Number.isFinite(parsed.y)
    ) {
      return { x: parsed.x, y: parsed.y };
    }
  } catch {
    // 本地存储损坏或被禁用时回落到默认位置
  }
  return null;
}

function clampPet(pos: { x: number; y: number }) {
  const maxX = Math.max(PET_MARGIN, mainSize.width - PET_SIZE - PET_MARGIN);
  const maxY = Math.max(PET_MARGIN, mainSize.height - PET_SIZE - PET_MARGIN);
  return {
    x: Math.min(Math.max(pos.x, PET_MARGIN), maxX),
    y: Math.min(Math.max(pos.y, PET_MARGIN), maxY)
  };
}

const resolvedPet = computed(() => {
  if (petPos.value) return clampPet(petPos.value);
  return clampPet({
    x: mainSize.width - PET_SIDE_GAP - PET_SIZE,
    y: mainSize.height - PET_BOTTOM_GAP - PET_SIZE
  });
});

const petStyle = computed(() => ({
  left: `${resolvedPet.value.x}px`,
  top: `${resolvedPet.value.y}px`
}));

/** 手动拖拽高度：未设置时让内容自适应，设置后限制在当前对话区高度内 */
const fixedBubbleHeight = computed(() => {
  const stored = bubbleSize.value?.height;
  if (!stored) return 0;
  const maxH = Math.max(BUBBLE_MIN_HEIGHT, mainSize.height - PET_MARGIN * 2);
  return Math.min(Math.max(stored, BUBBLE_MIN_HEIGHT), maxH);
});

function bubbleLayoutResult(cls: string, style: Record<string, string>) {
  const height = fixedBubbleHeight.value;
  return {
    cls: height ? `${cls} has-fixed-height` : cls,
    style: height ? { ...style, height: `${height}px` } : style
  };
}

/** 输入气泡锚定在桌宠旁：优先左侧，其次右侧；两侧都放不下时浮在上方或下方。
 *  底部固定的待审查卡片不移动，气泡在空间不足时收窄或抬到卡片上方，避免遮住按钮。 */
const bubbleLayout = computed(() => {
  if (!composerExpanded.value || petDragging.value || mainSize.width <= 0 || mainSize.height <= 0) {
    return { cls: 'is-left', style: {} as Record<string, string> };
  }
  const maxWidth = Math.max(BUBBLE_MIN_WIDTH, mainSize.width - PET_MARGIN * 2);
  const manualWidth = bubbleSize.value?.width;
  const width = manualWidth
    ? Math.min(Math.max(manualWidth, BUBBLE_MIN_WIDTH), maxWidth)
    : Math.min(BUBBLE_WIDTH, maxWidth);
  const pet = resolvedPet.value;
  const vertical: Record<string, string> = pet.y < 160
    ? { top: `${pet.y}px` }
    : { bottom: `${Math.max(PET_MARGIN, mainSize.height - pet.y - PET_SIZE)}px` };
  const leftSpace = pet.x - PET_GAP - PET_MARGIN;
  const rightSpace = mainSize.width - (pet.x + PET_SIZE) - PET_GAP - PET_MARGIN;

  const review = reviewRect;
  const hasReview = review.width > 0 && review.height > 0;
  const nearBottom = hasReview && pet.y + PET_SIZE + 130 > review.top;
  const overlapsReview = (left: number, w: number) =>
    nearBottom
    && left < review.left + review.width + PET_MARGIN
    && left + w > review.left - PET_MARGIN;

  if (leftSpace >= width && !overlapsReview(pet.x - PET_GAP - width, width)) {
    return bubbleLayoutResult('is-left', {
      width: `${width}px`,
      left: `${pet.x - PET_GAP - width}px`,
      ...vertical
    });
  }
  // 桌宠右侧若是卡片占位，优先收窄气泡贴在卡片右侧与桌宠之间，保持与审查入口同排
  if (hasReview && nearBottom && pet.x >= review.left + review.width) {
    const available = pet.x - PET_GAP - PET_MARGIN - (review.left + review.width);
    if (available >= BUBBLE_MIN_WIDTH) {
      const narrowed = Math.min(width, available);
      return bubbleLayoutResult('is-left', {
        width: `${narrowed}px`,
        left: `${pet.x - PET_GAP - narrowed}px`,
        ...vertical
      });
    }
  }
  if (rightSpace >= width && !overlapsReview(pet.x + PET_SIZE + PET_GAP, width)) {
    return bubbleLayoutResult('is-right', {
      width: `${width}px`,
      left: `${pet.x + PET_SIZE + PET_GAP}px`,
      ...vertical
    });
  }
  // 下方空间被固定卡片占满：把气泡抬到卡片上方，保留左右锚定
  if (hasReview && nearBottom && pet.y >= review.top + review.height) {
    const liftedBottom = Math.max(PET_MARGIN, mainSize.height - review.top + PET_GAP);
    const left = Math.min(
      Math.max(pet.x + PET_SIZE - PET_GAP - width, PET_MARGIN),
      Math.max(PET_MARGIN, mainSize.width - width - PET_MARGIN)
    );
    return bubbleLayoutResult('is-above is-raised', {
      width: `${width}px`,
      left: `${left}px`,
      bottom: `${liftedBottom}px`
    });
  }
  const left = Math.min(
    Math.max(pet.x + PET_SIZE - width, PET_MARGIN),
    Math.max(PET_MARGIN, mainSize.width - width - PET_MARGIN)
  );
  const spaceAbove = pet.y - PET_GAP - PET_MARGIN;
  if (spaceAbove >= 140) {
    return bubbleLayoutResult('is-above', {
      width: `${width}px`,
      left: `${left}px`,
      bottom: `${mainSize.height - pet.y + PET_GAP}px`
    });
  }
  return bubbleLayoutResult('is-above is-below', {
    width: `${width}px`,
    left: `${left}px`,
    top: `${pet.y + PET_SIZE + PET_GAP}px`
  });
});

/** 拖动气泡外角调整大小：侧边布局时手柄在远离桌宠的外侧，垂直方向随气泡伸缩方向换到自由角 */
const resizeCorner = computed(() => {
  if (!composerExpanded.value || petDragging.value) return '';
  const cls = bubbleLayout.value.cls;
  if (!cls || cls.includes('is-above')) return '';
  const side = cls.includes('is-right') ? 'right' : 'left';
  const growsDown = resolvedPet.value.y < 160;
  return `${growsDown ? 'bottom' : 'top'}-${side}`;
});

/** 小尖尖永远指向桌宠中心：按气泡实际盒子和桌宠中心计算相对位置 */
const bubbleTailStyle = computed(() => {
  const box = bubbleBox;
  if (!box.width || !box.height) return {} as Record<string, string>;
  const pad = 18;
  const petCenterX = resolvedPet.value.x + PET_SIZE / 2;
  const petCenterY = resolvedPet.value.y + PET_SIZE / 2;
  return {
    '--bubble-tail-x': `${Math.min(Math.max(petCenterX - box.left, pad), Math.max(pad, box.width - pad))}px`,
    '--bubble-tail-y': `${Math.min(Math.max(petCenterY - box.top, pad), Math.max(pad, box.height - pad))}px`
  };
});

const bubbleStyle = computed(() => ({
  ...bubbleLayout.value.style,
  ...bubbleTailStyle.value
}));

interface BubbleResizeDrag {
  pointerId: number;
  startX: number;
  startY: number;
  startW: number;
  startH: number;
  side: 'left' | 'right';
  growsDown: boolean;
  hadHeight: boolean;
}
let bubbleResizeDrag: BubbleResizeDrag | null = null;

function onBubbleResizeStart(e: PointerEvent) {
  if (e.button !== 0 || !bubbleEl.value) return;
  e.preventDefault();
  e.stopPropagation();
  const rect = bubbleEl.value.getBoundingClientRect();
  const cls = bubbleLayout.value.cls;
  bubbleResizeDrag = {
    pointerId: e.pointerId,
    startX: e.clientX,
    startY: e.clientY,
    startW: rect.width,
    startH: rect.height,
    side: cls.includes('is-right') ? 'right' : 'left',
    growsDown: resolvedPet.value.y < 160,
    hadHeight: bubbleSize.value?.height != null
  };
  bubbleResizing.value = true;
  window.addEventListener('pointermove', onBubbleResizeMove);
  window.addEventListener('pointerup', onBubbleResizeEnd);
  window.addEventListener('pointercancel', onBubbleResizeEnd);
}

function onBubbleResizeMove(e: PointerEvent) {
  const drag = bubbleResizeDrag;
  if (!drag || e.pointerId !== drag.pointerId) return;
  const dx = e.clientX - drag.startX;
  const dy = e.clientY - drag.startY;
  const pet = resolvedPet.value;
  const sideSpace = drag.side === 'left'
    ? pet.x - PET_GAP - PET_MARGIN
    : mainSize.width - (pet.x + PET_SIZE) - PET_GAP - PET_MARGIN;
  const maxW = Math.max(BUBBLE_MIN_WIDTH, Math.min(mainSize.width - PET_MARGIN * 2, sideSpace));
  const rawW = drag.side === 'left' ? drag.startW - dx : drag.startW + dx;
  const width = Math.round(Math.min(Math.max(rawW, BUBBLE_MIN_WIDTH), maxW));
  const next: { width?: number; height?: number } = { width };
  if (drag.hadHeight || Math.abs(dy) >= 3) {
    const maxH = Math.max(BUBBLE_MIN_HEIGHT, mainSize.height - PET_MARGIN * 2);
    const rawH = drag.growsDown ? drag.startH + dy : drag.startH - dy;
    next.height = Math.round(Math.min(Math.max(rawH, BUBBLE_MIN_HEIGHT), maxH));
  }
  bubbleSize.value = next;
}

function onBubbleResizeEnd(e: PointerEvent) {
  if (!bubbleResizeDrag || e.pointerId !== bubbleResizeDrag.pointerId) return;
  bubbleResizeDrag = null;
  bubbleResizing.value = false;
  window.removeEventListener('pointermove', onBubbleResizeMove);
  window.removeEventListener('pointerup', onBubbleResizeEnd);
  window.removeEventListener('pointercancel', onBubbleResizeEnd);
  persistBubbleSize();
  void nextTick(() => updateBubbleBox());
}

function persistBubbleSize() {
  try {
    if (bubbleSize.value) {
      localStorage.setItem(BUBBLE_SIZE_STORAGE, JSON.stringify(bubbleSize.value));
    } else {
      localStorage.removeItem(BUBBLE_SIZE_STORAGE);
    }
  } catch {
    // 尺寸记忆失败不影响本次调整
  }
}

function onBubbleResizeReset() {
  bubbleSize.value = null;
  persistBubbleSize();
  void nextTick(() => resizeInput());
}

function updateBubbleBox() {
  const el = bubbleEl.value;
  const main = mainEl.value;
  if (!el || !main) {
    bubbleBox.width = 0;
    bubbleBox.height = 0;
    return;
  }
  const r = el.getBoundingClientRect();
  const m = main.getBoundingClientRect();
  bubbleBox.left = r.left - m.left;
  bubbleBox.top = r.top - m.top;
  bubbleBox.width = r.width;
  bubbleBox.height = r.height;
}

watch(bubbleEl, (el, prev) => {
  if (prev && bubbleResizeObserver) bubbleResizeObserver.unobserve(prev);
  if (el && typeof ResizeObserver !== 'undefined') {
    if (!bubbleResizeObserver) bubbleResizeObserver = new ResizeObserver(updateBubbleBox);
    bubbleResizeObserver.observe(el);
    void nextTick(updateBubbleBox);
  } else {
    bubbleBox.width = 0;
    bubbleBox.height = 0;
  }
});

watch(
  [
    () => bubbleLayout.value.cls,
    () => bubbleLayout.value.style,
    () => resolvedPet.value.x,
    () => resolvedPet.value.y
  ],
  () => { void nextTick(updateBubbleBox); }
);

watch(
  () => bubbleSize.value?.height != null,
  (manual) => {
    if (!manual) void nextTick(() => resizeInput());
  }
);

interface PetDragState {
  pointerId: number;
  startX: number;
  startY: number;
  originX: number;
  originY: number;
  moved: boolean;
}
let petDrag: PetDragState | null = null;
let suppressPetToggle = false;
let suppressToggleTimer: number | undefined;

function onPetPointerDown(e: PointerEvent) {
  if (e.button !== 0 || petDragging.value) return;
  const origin = resolvedPet.value;
  petDrag = {
    pointerId: e.pointerId,
    startX: e.clientX,
    startY: e.clientY,
    originX: origin.x,
    originY: origin.y,
    moved: false
  };
  window.addEventListener('pointermove', onPetPointerMove);
  window.addEventListener('pointerup', onPetRelease);
  window.addEventListener('pointercancel', onPetRelease);
}

function onPetPointerMove(e: PointerEvent) {
  if (!petDrag || e.pointerId !== petDrag.pointerId) return;
  const dx = e.clientX - petDrag.startX;
  const dy = e.clientY - petDrag.startY;
  if (!petDrag.moved) {
    if (Math.hypot(dx, dy) < 4) return;
    petDrag.moved = true;
    petDragging.value = true;
    composerExpanded.value = false;
  }
  petPos.value = clampPet({ x: petDrag.originX + dx, y: petDrag.originY + dy });
}

function onPetRelease(e: PointerEvent) {
  if (!petDrag || e.pointerId !== petDrag.pointerId) return;
  const moved = petDrag.moved;
  petDrag = null;
  window.removeEventListener('pointermove', onPetPointerMove);
  window.removeEventListener('pointerup', onPetRelease);
  window.removeEventListener('pointercancel', onPetRelease);
  petDragging.value = false;
  if (!moved) return;
  persistPetPos();
  // 拖动结束浏览器仍可能补发一次 click，短暂屏蔽避免刚拖完又被收起
  suppressPetToggle = true;
  if (suppressToggleTimer) window.clearTimeout(suppressToggleTimer);
  suppressToggleTimer = window.setTimeout(() => {
    suppressPetToggle = false;
    suppressToggleTimer = undefined;
  }, 0);
  composerExpanded.value = true;
  void nextTick(() => resizeInput());
}

function onPetToggle() {
  if (suppressPetToggle) return;
  toggleComposer();
}

function persistPetPos() {
  if (!petPos.value) return;
  try {
    localStorage.setItem(PET_POS_STORAGE, JSON.stringify(petPos.value));
  } catch {
    // 位置记忆失败不影响本次拖动
  }
}

function updateReviewRect() {
  const dock = reviewDockEl.value;
  const main = mainEl.value;
  if (!dock || !main) {
    reviewRect.width = 0;
    reviewRect.height = 0;
    return;
  }
  // 卡片本体未渲染时（没有待审查改动）按宽高 0 处理
  const card = dock.firstElementChild as HTMLElement | null;
  if (!card) {
    reviewRect.width = 0;
    reviewRect.height = 0;
    return;
  }
  const r = card.getBoundingClientRect();
  const m = main.getBoundingClientRect();
  if (r.width === 0 || r.height === 0) {
    reviewRect.width = 0;
    reviewRect.height = 0;
    return;
  }
  reviewRect.left = r.left - m.left;
  reviewRect.top = r.top - m.top;
  reviewRect.width = r.width;
  reviewRect.height = r.height;
}

function updateMainSize() {
  const el = mainEl.value;
  if (!el) return;
  mainSize.width = el.clientWidth;
  mainSize.height = el.clientHeight;
  updateReviewRect();
  updateBubbleBox();
}

/** 待审查卡片是否可见：与 PendingChangesCard 的 visible 判定保持一致 */
const hasPendingReview = computed(() => {
  const cs = chat.changeSet;
  if (cs) return cs.changes.some((c) => c.status === 'PENDING');
  return chat.pendingChanges.length > 0;
});

watch(
  [hasPendingReview, () => chat.changeSet?.changes?.length ?? 0],
  () => {
    // 等卡片挂载 / 抽屉展开改变尺寸后刷新避让矩形
    void nextTick(() => {
      updateReviewRect();
      window.setTimeout(updateReviewRect, 0);
    });
  }
);

onMounted(() => {
  updateMainSize();
  if (mainEl.value && typeof ResizeObserver !== 'undefined') {
    mainResizeObserver = new ResizeObserver(updateMainSize);
    mainResizeObserver.observe(mainEl.value);
  }
  if (reviewDockEl.value && typeof ResizeObserver !== 'undefined') {
    reviewResizeObserver = new ResizeObserver(updateReviewRect);
    reviewResizeObserver.observe(reviewDockEl.value);
    const card = reviewDockEl.value.firstElementChild;
    if (card) reviewResizeObserver.observe(card);
  }
  window.addEventListener('resize', updateMainSize);
});

onUnmounted(() => {
  mainResizeObserver?.disconnect();
  mainResizeObserver = null;
  reviewResizeObserver?.disconnect();
  reviewResizeObserver = null;
  bubbleResizeObserver?.disconnect();
  bubbleResizeObserver = null;
  window.removeEventListener('resize', updateMainSize);
  window.removeEventListener('pointermove', onPetPointerMove);
  window.removeEventListener('pointerup', onPetRelease);
  window.removeEventListener('pointercancel', onPetRelease);
  window.removeEventListener('pointermove', onBubbleResizeMove);
  window.removeEventListener('pointerup', onBubbleResizeEnd);
  window.removeEventListener('pointercancel', onBubbleResizeEnd);
  if (suppressToggleTimer) window.clearTimeout(suppressToggleTimer);
  if (petDoneTimer) window.clearTimeout(petDoneTimer);
});

// ——— 空态：打开项目文件夹 + 仓库感知提示 ———
const DEFAULT_HINTS = [
  '解释这个项目的结构和入口',
  '运行现有测试并处理失败',
  '找出并修复一个小 bug'
];
const HINT_PRESETS: { files: string[]; hints: string[] }[] = [
  {
    files: ['pom.xml', 'build.gradle', 'build.gradle.kts'],
    hints: ['梳理项目的模块结构和入口', '编译并运行现有测试，修掉失败项', '给核心业务加一个小功能']
  },
  {
    files: ['package.json'],
    hints: ['解释项目的启动入口和主要模块', '运行现有测试并修复失败', '排查并修复一个小 bug']
  },
  {
    files: ['pyproject.toml', 'requirements.txt', 'setup.py', 'pipfile'],
    hints: ['检查项目结构和依赖配置', '运行测试并修复失败用例', '为现有函数补充边界处理和测试']
  },
  {
    files: ['go.mod'],
    hints: ['梳理项目的包结构和入口', '运行 go test 并修复失败', '排查并修复一个小问题']
  },
  {
    files: ['cargo.toml'],
    hints: ['梳理 crate 结构和入口', '运行 cargo test 并修复失败', '排查并修复一个小问题']
  }
];

const rootEntryNames = ref<string[]>([]);
const repoHints = ref<string[]>(DEFAULT_HINTS.slice());
const pickingProject = ref(false);
let repoHintsSeq = 0;

function buildRepoHints(files: string[]): string[] {
  const lower = new Set(files.map((n) => n.toLowerCase()));
  const matched = HINT_PRESETS.find((preset) => preset.files.some((f) => lower.has(f)));
  return (matched ? matched.hints : DEFAULT_HINTS).slice(0, 3);
}

const currentProjectSessions = computed(() => {
  const id = project.currentProjectId;
  return id == null ? [] : (chat.sessionsByProject[id] ?? []);
});

/** 默认项目仍指向数据目录下的空工作区、且名称未被改过时，视为「还没有打开项目」 */
const hasOpenedProject = computed(() => {
  if (!hasLocalWorkspace.value) return true;
  const p = project.currentProject;
  if (!p || !p.workspacePath) return false;
  const untouchedDefault = p.defaultFlag && p.name === '默认项目'
    && !p.instruction && currentProjectSessions.value.length === 0;
  return !untouchedDefault || rootEntryNames.value.length > 0;
});

const currentWorkspaceName = computed(() => project.currentProject?.name || '当前工作区');

const composerPlaceholder = computed(() => {
  if (modelsLoaded.value && modelOptions.value.length === 0) return '先配置模型服务，再开始…';
  return chat.pendingUserQuestion ? '输入回答…' : '输入消息…';
});

async function refreshRepoHints() {
  const seq = ++repoHintsSeq;
  const p = project.currentProject;
  if (!p || !hasLocalWorkspace.value || !p.workspacePath) {
    rootEntryNames.value = [];
    repoHints.value = DEFAULT_HINTS.slice();
    return;
  }
  try {
    const entries = await workspaceApi.listWorkspaceFiles(p.id, '', false);
    if (seq !== repoHintsSeq) return;
    rootEntryNames.value = entries.map((e) => e.name);
    repoHints.value = buildRepoHints(entries.filter((e) => !e.isDirectory).map((e) => e.name));
  } catch {
    if (seq !== repoHintsSeq) return;
    rootEntryNames.value = [];
    repoHints.value = DEFAULT_HINTS.slice();
  }
}

watch(
  () => [project.currentProjectId, project.currentProject?.workspacePath, project.currentProject?.name, project.currentProject?.instruction],
  () => { void refreshRepoHints(); },
  { immediate: true }
);

function fillHint(hint: string) {
  inputText.value = hint;
  focusComposer();
}

function folderBaseName(path: string): string {
  const trimmed = path.replace(/[\\/]+$/, '');
  const parts = trimmed.split(/[\\/]/);
  return parts[parts.length - 1] || '新工作区';
}

async function openProjectFolder() {
  if (pickingProject.value) return;
  pickingProject.value = true;
  try {
    const picked = await workspaceApi.pickFolder();
    if (!picked) return;
    const p = project.currentProject;
    if (!p) return;
    const folderName = folderBaseName(picked).slice(0, 100);
    const untouchedDefault = p.defaultFlag && p.name === '默认项目'
      && !p.instruction && currentProjectSessions.value.length === 0;
    if (untouchedDefault) {
      // 默认项目还是空的：直接绑定并把名称改成文件夹名，避免侧栏出现两个重复项目
      await project.setWorkspacePath(picked);
      if (folderName && folderName !== p.name) await project.rename(p.id, folderName);
      await refreshRepoHints();
      ElMessage.success(`已打开项目「${folderName || p.name}」`);
    } else {
      const created = await project.create(folderName);
      await project.setWorkspacePath(picked);
      chat.onProjectChanged();
      await chat.loadAllSessions();
      ElMessage.success(`已打开项目「${created.name}」`);
    }
  } catch (e) {
    ElMessage.error(e instanceof Error && e.message ? e.message : '打开项目文件夹失败');
  } finally {
    pickingProject.value = false;
  }
}

// ——— P5-11-3：长会话窗口化渲染 ———
/** 超过这个条数才启用窗口化；更短的会话保持全量渲染，行为与改造前一致 */
const VIRTUAL_MESSAGE_THRESHOLD = 200;
/** 与 `.messages` 的 flex gap 保持一致，占位高度需要扣掉一份 */
const MESSAGE_GAP = 18;
const virtualEnabled = computed(() => chat.messages.length > VIRTUAL_MESSAGE_THRESHOLD);
const {
  visibleItems: visibleMessages,
  range: virtualRange,
  layoutVersion: virtualLayoutVersion,
  registerItem: registerVirtualItem,
  onScroll: virtualOnScroll,
  scrollToIndex: virtualScrollToIndex,
  offsetOfIndex: virtualOffsetOfIndex,
  syncViewport: syncVirtualViewport,
  reset: resetVirtual,
  dispose: disposeVirtual
} = useVirtualMessages({
  scroller: messagesEl,
  items: () => chat.messages,
  enabled: () => virtualEnabled.value
});

/** 模板 ref 回调：ChatMessage 是组件，取根元素实测高度 */
function registerMessageEl(id: number, el: Element | ComponentPublicInstance | null) {
  const node = el && '$el' in (el as object) ? (el as ComponentPublicInstance).$el : el;
  registerVirtualItem(id, (node as Element | null) ?? null);
}

// ——— P5-12-1：空态 ———
//会话头三个可切换参数：模型 / 推理强度 / 工作权限（选择对后续消息生效，并随请求下发）
const PERMISSION_LABELS: Record<PermissionLevel, string> = {
  MANUAL: '手动审批',
  AUTO: '自动审批',
  FULL: '完全权限',
  READ_ONLY: '只读'
};

const permissionLabel = computed(() => PERMISSION_LABELS[chat.permission] ?? '手动审批');

// ——— 推理强度：只有模型原生支持时才放出低/中/高 ———
// 模型目录：全部从后端 /api/settings/models 拉取；拉不到时显示空列表让界面提示先配 Key
// 存在 chat store 里，工作台上下文胶囊复用同一份目录，不新增请求
const { modelOptions } = storeToRefs(chat);

const currentModelInfo = computed(() => modelOptions.value.find((m) => m.id === chat.model));
// 模型目录里查不到（未配 Key / 列表未加载）时不武断禁用；真正发参数时后端会明确报错，不静默改档
const effortSupported = computed(() => currentModelInfo.value?.supportsReasoningEffort !== false);

// 切会话 / 切模型后可能出现「当前档位已不可用」：静默回到自动，避免继续发一个发不出去的档位
watch(effortSupported, (supported) => {
  if (!supported && chat.reasoningEffort !== 'AUTO') chat.reasoningEffort = 'AUTO';
});

function onModelChange(model: string) {
  const info = modelOptions.value.find((m) => m.id === model);
  // provider 与模型一起切换：多厂商下同名模型可能出现在多家服务
  chat.setModel(model, info?.provider);
  // 界面已不提供推理强度入口；老会话遗留的非 AUTO 档位在当前模型不支持时静默回到自动
  if (info?.supportsReasoningEffort === false && chat.reasoningEffort !== 'AUTO') {
    chat.reasoningEffort = 'AUTO';
  }
}
async function onPermissionChange(permission: string) {
  // 完全权限会跳过命令与写文件的审批，切换前必须让用户明确知晓
  if (permission === 'FULL' && chat.permission !== 'FULL' && !(await confirmFullPermission())) {
    return;
  }
  chat.setPermission(permission as PermissionLevel);
}

// 斜杠命令：输入 / 后浮层列出可用命令，↑↓ 切换、Tab 补全、Enter 执行、Esc 关闭
interface SlashCommand {
  name: string;
  icon: string;
  hint: string;
  /** 执行命令；args 为命令名后面的参数 */
  run: (args: string) => void;
}

// ——— 首启：模型未配置时把输入框换成配置引导 ———
const router = useRouter();
const modelsLoaded = ref(false);

function goConfigureModel() {
  router.push({ path: '/settings', query: { tab: 'models' } });
}

/**
 * 模型校正：只有「当前模型不在可用列表」时才兜底换模型。
 *
 * <p>旧会话里可能记着已下线的模型名（或 provider 换了模型清单），原样发出去必然 404；
 * 已经可用的模型一律不动——用户选了什么就发什么，不允许被静默改写。
 */
function reconcileModelSelection() {
  if (!modelOptions.value.length) return;
  if (modelOptions.value.some((m) => m.id === chat.model)) return;
  const fallback = modelOptions.value.find((m) => m.id === chat.defaultModel)
    ?? modelOptions.value[0];
  if (!fallback) return;
  const previous = chat.model;
  chat.setModel(fallback.id, fallback.provider);
  if (previous) {
    ElMessage.info(`原模型「${previous}」已失效，现已改用「${fallback.id}」`);
  }
}

async function loadModelOptions() {
  try {
    const list = await settingsApi.listModels();
    modelOptions.value = list.filter((m) => m.available);
    reconcileModelSelection();
  } catch {
    // 后端未就绪：保持空列表，不阻塞聊天页
  } finally {
    // 拉取结束后空态才能判断「没有模型」还是「还在检查」，避免闪一下配置引导
    modelsLoaded.value = true;
  }
}

// 切会话时 chat.model 会恢复成会话里存的值；旧会话可能存着已下线模型，这里再校验一次
watch([() => chat.model, modelOptions], () => reconcileModelSelection());

const MODEL_ALIASES: Record<string, string> = {};

const PERMISSION_ALIASES: Record<string, PermissionLevel> = {
  manual: 'MANUAL',
  auto: 'AUTO',
  full: 'FULL',
  'readonly': 'READ_ONLY',
  'read-only': 'READ_ONLY'
};

const SLASH_COMMANDS: SlashCommand[] = [
  {
    name: 'clear',
    icon: 'trash',
    hint: '清空对话并开启新会话（历史仍留在左侧）',
    run: () => {
      if (chat.isProcessing) {
        ElMessage.warning('正在生成，先停止再清空');
        return;
      }
      chat.startNewSession();
      ElMessage.success('已开启新会话，之前的对话仍保存在左侧列表');
    }
  },
  {
    name: 'model',
    icon: 'cpu',
    hint: '查看或切换对话模型：/model reasoner',
    run: (args) => {
      const key = args.toLowerCase();
      const availableIds = modelOptions.value.map((m) => m.id).join(' / ');
      if (!key) {
        ElMessage.info(`当前模型：${chat.model}；可切换：${availableIds}`);
        return;
      }
      const aliased = MODEL_ALIASES[key] ?? key;
      const info = modelOptions.value.find((m) => m.id.toLowerCase() === aliased);
      if (!info) {
        ElMessage.warning(`未知模型「${args}」，可用 ${availableIds}`);
        return;
      }
      chat.setModel(info.id, info.provider);
      ElMessage.success(`已切换到 ${info.id}`);
    }
  },
  {
    name: 'permission',
    icon: 'shield',
    hint: '查看或调整工作权限：/permission auto',
    run: (args) => {
      const key = args.toLowerCase();
      if (!key) {
        ElMessage.info(`当前权限：${permissionLabel.value}；切换用 /permission manual|auto|full`);
        return;
      }
      const permission = PERMISSION_ALIASES[key];
      if (!permission) {
        ElMessage.warning(`未知权限「${args}」，可用 manual / auto / full`);
        return;
      }
      chat.setPermission(permission);
      ElMessage.success(`已切换到 ${PERMISSION_LABELS[permission]}`);
    }
  },
  {
    name: 'rules',
    icon: 'file-text',
    hint: '管理本会话的临时指令：查看、添加、开关（仅当前会话生效，覆盖全局与项目规则）',
    run: () => {
      rulesDialogVisible.value = true;
    }
  },
  {
    name: 'help',
    icon: 'help',
    hint: '列出所有可用命令',
    // 面板本身就是命令清单，把输入框还原成「/」重新展开即可
    run: () => {
      inputText.value = '/';
    }
  }
];

// 只在输入「/ + 命令名」阶段弹面板；出现空格进入写参数阶段后收起，避免挡住输入
const slashToken = computed(() => {
  const text = inputText.value;
  if (!text.startsWith('/')) return null;
  const rest = text.slice(1);
  return /\s/.test(rest) ? null : rest.toLowerCase();
});
const paletteVisible = computed(() => slashToken.value != null);
const matchedCommands = computed(() =>
  slashToken.value == null ? [] : SLASH_COMMANDS.filter((c) => c.name.startsWith(slashToken.value as string))
);
const paletteIndex = ref(0);

// 过滤结果变化后把选中项拉回第一行，避免越界
watch(matchedCommands, () => {
  paletteIndex.value = 0;
});

function resetInput() {
  inputText.value = '';
  closeMention();
  if (inputEl.value) inputEl.value.style.height = 'auto';
}

/** 解析并执行 "/name args"；未知命令只提示、不清空输入，方便用户改字 */
function runSlashCommand(raw: string) {
  const body = raw.trim().slice(1);
  const [name, ...rest] = body.split(/\s+/);
  const args = rest.join(' ').trim();
  const cmd = SLASH_COMMANDS.find((c) => c.name === name.toLowerCase());
  if (!cmd) {
    ElMessage.warning('未知命令，输入 /help 查看可用命令');
    return;
  }
  resetInput();
  cmd.run(args);
  inputEl.value?.focus();
}

function runCommandAt(index: number) {
  const cmd = matchedCommands.value[index];
  if (cmd) runSlashCommand('/' + cmd.name);
}

// @ 引用工作区文件：选中后只是往消息里插入 "@相对路径"，
// 具体内容由 Agent 用 read_file 读取（工作区结构已在 system prompt 里）
const mentionOpen = ref(false);
const mentionStart = ref<number | null>(null);
const mentionQuery = ref('');
// @ 面板候选：工作区文件（插入相对路径）+ 历史会话（插入 @会话:《标题》）
interface MentionItem {
  key: string;
  kind: 'file' | 'session';
  name: string;
  desc: string;
}
const mentionItems = ref<MentionItem[]>([]);
const mentionIndex = ref(0);
const MAX_MENTION_SESSIONS = 5;
let mentionTimer: number | undefined;
let mentionSeq = 0;

const mentionEmptyText = computed(() => {
  if (!project.currentProject?.workspacePath) return '当前工作区还没绑定文件夹，也没有匹配的会话';
  return mentionQuery.value ? '没有匹配的文件或会话' : '输入文件名或会话标题开始搜索';
});

/** 从光标往前找最近的 @，拿到引用关键字并触发搜索（中文写作常没有空格，不要求 @ 前有空白） */
function updateMention(el: HTMLTextAreaElement) {
  const text = el.value;
  const caret = el.selectionStart ?? text.length;
  const at = text.slice(0, caret).lastIndexOf('@');
  if (at < 0) {
    closeMention();
    return;
  }
  const query = text.slice(at + 1, caret);
  // 关键字里出现空白说明已经写完路径（或换行），收起面板
  if (/\s/.test(query)) {
    closeMention();
    return;
  }
  mentionStart.value = at;
  mentionQuery.value = query;
  mentionOpen.value = true;
  window.clearTimeout(mentionTimer);
  mentionTimer = window.setTimeout(() => searchMention(query), 250);
}

function closeMention() {
  mentionOpen.value = false;
  mentionStart.value = null;
  mentionQuery.value = '';
  mentionItems.value = [];
  mentionIndex.value = 0;
  window.clearTimeout(mentionTimer);
}

async function searchMention(query: string) {
  if (!project.currentProjectId || !query) {
    mentionItems.value = [];
    return;
  }
  const seq = ++mentionSeq;
  const kw = query.toLowerCase();

  // 会话：从侧栏已加载的会话列表本地过滤（只列当前工作区、排除正在对话的会话）
  const sessionItems: MentionItem[] = chat.sessions
    .filter((s) => s.id !== chat.currentSessionId)
    .filter((s) => (s.title || '').toLowerCase().includes(kw))
    .slice(0, MAX_MENTION_SESSIONS)
    .map((s) => ({
      key: `session-${s.id}`,
      kind: 'session' as const,
      name: s.title || `会话${s.id}`,
      desc: '历史会话 · 仅作背景参考'
    }));

  let fileItems: MentionItem[] = [];
  if (project.currentProject?.workspacePath) {
    try {
      const list = await workspaceApi.searchWorkspaceFiles(project.currentProjectId, query);
      fileItems = list.map((f) => ({
        key: `file-${f.relativePath}`,
        kind: 'file' as const,
        name: f.name,
        desc: f.relativePath
      }));
    } catch {
      fileItems = [];
    }
  }
  // 只认最后一次请求，避免慢请求把新关键字的结果覆盖掉
  if (seq !== mentionSeq) return;
  mentionItems.value = [...sessionItems, ...fileItems];
  mentionIndex.value = 0;
}

/** 会话插入 @会话:《标题》（后端取最近问答作背景），文件插入 @相对路径 */
function selectMention(item: MentionItem) {
  const el = inputEl.value;
  const current = el?.value ?? inputText.value;
  const caret = el?.selectionStart ?? current.length;
  const start = mentionStart.value ?? caret;
  const insert =
    (item.kind === 'session'
      ? `@会话:《${item.name}》`
      : `@${item.desc}`) + ' ';
  inputText.value = current.slice(0, start) + insert + current.slice(caret);
  closeMention();
  nextTick(() => {
    el?.focus();
    const pos = start + insert.length;
    el?.setSelectionRange(pos, pos);
  });
}

function onInputClick(e: MouseEvent) {
  updateMention(e.target as HTMLTextAreaElement);
}

// 草稿跨会话持久化：每个会话存一份未发送的输入文字（新会话按工作区区分），
// 切会话 / 刷新页面时回填，避免写到一半切走或刷新就丢字。
// 注意放在 mention 相关 ref 之后初始化：immediate 回调会调用 closeMention()。
const draftKey = computed(() =>
  chat.currentSessionId != null ? String(chat.currentSessionId) : `new-${project.currentProjectId ?? 'none'}`
);

function resizeInput() {
  const el = inputEl.value;
  if (!el) return;
  // 气泡被手动拉高时，输入区填满剩余空间并内部滚动，不再自动撑高
  if (bubbleSize.value?.height) return;
  el.style.height = 'auto';
  el.style.height = Math.min(el.scrollHeight, 140) + 'px';
}

function fillInput(text: string) {
  inputText.value = text;
  closeMention();
  nextTick(resizeInput);
}

// 每敲一个字就落盘；空串由 store 视为删除该会话草稿
watch(inputText, (text) => chat.saveDraft(draftKey.value, text));

watch(
  draftKey,
  (key, oldKey) => {
    // 新会话首次发送后拿到后端 sessionId：这仍是同一次输入，把草稿和附件挪到正式键上，不覆盖已输入内容
    if (oldKey && oldKey.startsWith('new-') && chat.currentSessionId != null) {
      chat.clearDraft(oldKey);
      chat.clearDraftChips(oldKey);
      if (inputText.value) chat.saveDraft(key, inputText.value);
      chat.saveDraftChips(key);
      return;
    }
    fillInput(chat.draftFor(key));
    // 回填该会话未发送的附件（已发送的附件仍由 switchSession 的 sessionAttachments 负责）
    chat.restoreDraftChips(key);
  },
  { immediate: true }
);

onMounted(() => {
  // P5-11-3：首屏布局完成后同步一次视口高度，窗口化渲染才有正确的可视范围
  nextTick(() => {
    syncVirtualViewport();
    updateActiveTurn();
  });
  loadModelOptions();
});

onUnmounted(disposeVirtual);

/** 消息底部文件清单点击：直接用编辑器打开该文件（本次改动会在文件里标色） */
function openChangeFromMessage(path: string, action?: string) {
  // 已删除的文件在编辑器里打不开，内容可在「待审查改动」中回看并撤回
  if (action === 'delete') {
    ElMessage.info('该文件已删除，可在「待审查改动」中撤回');
    return;
  }
  chat.openFile(path);
}

// ——— P5-10：断线续传状态条 ———
let streamNoticeTimer: number | undefined;
const streamNotice = computed(() => {
  switch (chat.streamStatus) {
    case 'reconnecting':
      return '连接中断，正在从未完成的位置恢复…';
    case 'recovered':
      return chat.recoveredTruncated
        ? '已恢复：超长回答只保留了前 2 万字'
        : '已恢复：内容已从断点续上';
    case 'interrupted':
      return '连接中断，已保留已生成的内容';
    default:
      return '';
  }
});
// 「已恢复」是正向提示，几秒后自动收起；中断提示保留，等用户处理
watch(
  () => chat.streamStatus,
  (status) => {
    if (streamNoticeTimer) {
      window.clearTimeout(streamNoticeTimer);
      streamNoticeTimer = undefined;
    }
    if (status === 'recovered') {
      streamNoticeTimer = window.setTimeout(() => {
        chat.clearStreamNotice();
        streamNoticeTimer = undefined;
      }, 4000);
    }
  }
);

// 失败标记挂在提问气泡上：找到紧邻的下一条失败回复
function failedReplyFor(m: UiMessage): UiMessage | undefined {
  if (m.role !== 'user') return undefined;
  const idx = chat.messages.findIndex((x) => x.id === m.id);
  const next = idx >= 0 ? chat.messages[idx + 1] : undefined;
  return next && next.role === 'assistant' && next.failed ? next : undefined;
}

// 第六十八批 A2 / P5-12-4：当前会话所有**未处理**待审批项按队列渲染——
// 已 resolved 的审批留在数组里给 resolved 态过渡用，队列必须过滤掉。
const activeApprovals = computed(() => {
  return chat.pendingApprovals.filter(
    (a) => a.sessionId === chat.currentSessionId && !a.resolved
  );
});

// ——— 桌宠眼睛状态：等待确认 > 运行中 > 出错 / 完成（短时反馈后回到常态） ———
const lastAssistantMessage = computed(() => {
  for (let i = chat.messages.length - 1; i >= 0; i--) {
    if (chat.messages[i].role === 'assistant') return chat.messages[i];
  }
  return undefined;
});

function computePetState(): PetState {
  if (activeApprovals.value.length > 0 || chat.pendingUserQuestion) return 'waiting';
  if (chat.isProcessing) return 'running';
  if (lastAssistantMessage.value?.failed) return 'error';
  return 'idle';
}

watch(
  [
    () => chat.isProcessing,
    () => chat.pendingUserQuestion,
    () => activeApprovals.value.length,
    () => lastAssistantMessage.value?.failed,
    () => lastAssistantMessage.value?.id
  ],
  () => {
    const next = computePetState();
    if (next === 'idle' && petState.value === 'running') {
      // 刚跑完：先给一次完成反馈，再回到常态；完成反馈不盖住等待/出错
      if (petDoneTimer) window.clearTimeout(petDoneTimer);
      petState.value = 'done';
      petDoneTimer = window.setTimeout(() => {
        petDoneTimer = undefined;
        if (computePetState() === 'idle') petState.value = 'idle';
      }, 3200);
      return;
    }
    if (petDoneTimer) {
      window.clearTimeout(petDoneTimer);
      petDoneTimer = undefined;
    }
    petState.value = next;
  },
  { immediate: true }
);

// P5-10-2：当前选中审批 + 可批量允许的低风险项（判定与后端白名单一致）
const selectedApprovalId = ref<string | null>(null);
const batchableApprovals = computed(() => activeApprovals.value.filter(isBatchApprovable));

/** 队列变化时收口选中项：仍在就保留；被移除则优先选同位置后一项，没有后一项选前一项 */
watch(
  () => activeApprovals.value.map((a) => a.approvalId),
  (ids, oldIds) => {
    if (!ids.length) {
      selectedApprovalId.value = null;
      return;
    }
    if (selectedApprovalId.value && ids.includes(selectedApprovalId.value)) return;
    const oldIdx = oldIds ? oldIds.indexOf(selectedApprovalId.value ?? '') : -1;
    const nextIdx = oldIdx >= 0 ? Math.min(oldIdx, ids.length - 1) : 0;
    selectedApprovalId.value = ids[nextIdx];
  },
  { immediate: true, flush: 'post' }
);

function selectApproval(approvalId: string) {
  selectedApprovalId.value = approvalId;
  scrollSelectedApproval();
}

function scrollSelectedApproval() {
  nextTick(() => {
    const id = selectedApprovalId.value;
    if (!id || !approvalZoneEl.value) return;
    approvalZoneEl.value
      .querySelector<HTMLElement>(`[data-approval-id="${id}"]`)
      ?.scrollIntoView({ block: 'nearest' });
  });
}

/** J/K 在当前队列内移动，到边界后停止，不循环 */
function moveApprovalSelection(delta: number) {
  const list = activeApprovals.value;
  if (!list.length) return;
  const idx = list.findIndex((a) => a.approvalId === selectedApprovalId.value);
  const next = Math.max(0, Math.min(list.length - 1, (idx < 0 ? 0 : idx) + delta));
  selectedApprovalId.value = list[next].approvalId;
  scrollSelectedApproval();
}

function approveLowRiskBatch() {
  void chat.approveBatch(batchableApprovals.value.map((a) => a.approvalId));
}

/** P5-10-2：输入框内打字不触发 J/K 移动 */
function isTypingTarget(target: EventTarget | null): boolean {
  const el = target as HTMLElement | null;
  return !!el?.closest('input, textarea, select, [contenteditable="true"]');
}

// P5-12-4：轨迹面板点「待审批」步骤时，滚到审批区并短暂高亮
const approvalZoneEl = ref<HTMLElement>();
const approvalFlash = ref(false);
let approvalFlashTimer: number | undefined;
watch(
  () => chat.approvalFocusToken,
  () => {
    if (!activeApprovals.value.length) return;
    nextTick(() => {
      approvalZoneEl.value?.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
      approvalFlash.value = true;
      if (approvalFlashTimer) window.clearTimeout(approvalFlashTimer);
      approvalFlashTimer = window.setTimeout(() => {
        approvalFlash.value = false;
        approvalFlashTimer = undefined;
      }, 1200);
    });
  }
);

// 离开底部超过一段距离才显示「回到底部」，避免在底部时白占位置
const SCROLL_BOTTOM_GAP = 80;
const showScrollBottom = ref(false);
/** 用户是否仍停留在底部；向上翻阅历史时不再被流式内容强行拉回 */
const autoFollow = ref(true);

// P5-11-3：跟底也走合帧，避免每个流式 chunk 触发一次强制布局
const followScroll = createFrameThrottle<void>(() => {
  const el = messagesEl.value;
  if (!el || !autoFollow.value) return;
  el.scrollTop = el.scrollHeight;
  showScrollBottom.value = false;
});

/**
 * 只观察消息条数与最后一条的长度变化，避免每个 chunk 深遍历整个消息数组。
 * 普通文本、思考、工具、改动任一增长都意味着气泡高度可能变化。
 */
const followKey = computed(() => {
  const list = chat.messages;
  const last = list[list.length - 1];
  return [
    list.length,
    last?.content?.length ?? 0,
    last?.thinking?.length ?? 0,
    last?.reasoning?.length ?? 0,
    last?.tools?.length ?? 0,
    last?.changes?.length ?? 0,
    last?.streaming ? 1 : 0
  ].join(':');
});

watch(followKey, () => followScroll.push(), { flush: 'post' });

// 切会话 / 重新加载：清空高度缓存，恢复自动跟随并回到底部（与改造前一致）
watch(
  () => chat.messages,
  () => {
    autoFollow.value = true;
    resetVirtual();
    followScroll.push();
  },
  { flush: 'post' }
);

// 虚拟化下实测高度回填会把占位换成真实高度，补一次跟底，避免停在半路
watch(virtualLayoutVersion, () => followScroll.push(), { flush: 'post' });

function onScroll() {
  const el = messagesEl.value;
  if (!el) return;
  const distance = el.scrollHeight - el.scrollTop - el.clientHeight;
  showScrollBottom.value = distance > SCROLL_BOTTOM_GAP;
  autoFollow.value = distance <= SCROLL_BOTTOM_GAP;
  virtualOnScroll();
  updateActiveTurn();
}

/** 统一的消息定位：虚拟窗口下先按估算偏移滚动，渲染后按实测高度校正一次 */
async function scrollToMessage(id: number, block: ScrollLogicalPosition = 'center') {
  const el = messagesEl.value;
  if (!el) return;
  const idx = chat.messages.findIndex((m) => m.id === id);
  if (idx < 0) return;
  if (virtualEnabled.value) {
    virtualScrollToIndex(idx);
    await nextTick();
  }
  let node = el.querySelector<HTMLElement>(`[data-msg-id="${id}"]`);
  if (!node && virtualEnabled.value) {
    // 估算高度偏差过大时目标仍未进入窗口，再校正一次
    virtualScrollToIndex(idx);
    await nextTick();
    node = el.querySelector<HTMLElement>(`[data-msg-id="${id}"]`);
  }
  node?.scrollIntoView({ block, behavior: isReducedMotion() ? 'auto' : 'smooth' });
}

/** 全文搜索命中后定位：等消息渲染完，滚动到那条消息并清空定位目标 */
function scrollToFocusedMessage() {
  const targetId = chat.focusMessageId;
  if (targetId == null) return;
  nextTick(() => {
    const local = chat.messages.find((m) => m.sourceId === targetId);
    if (local) void scrollToMessage(local.id);
    chat.focusMessageId = null;
  });
}

// 侧栏点「正文命中」后 store 设置目标消息 id，这里负责滚动过去
watch(() => chat.focusMessageId, scrollToFocusedMessage);

// ===== 会话缩略导航（右侧横线） =====
interface TurnEntry {
  /** 该轮用户消息的本地 id，同时用于 DOM 定位 */
  id: number;
  question: string;
  answer: string;
}

/** 每轮 = 一条用户消息 + 紧随其后的一条助手消息；hint 提示不算一轮 */
const turns = computed<TurnEntry[]>(() => {
  const list: TurnEntry[] = [];
  const msgs = chat.messages;
  for (let i = 0; i < msgs.length; i++) {
    const m = msgs[i];
    if (m.role !== 'user') continue;
    let answer = '';
    for (let j = i + 1; j < msgs.length; j++) {
      const next = msgs[j];
      if (next.role === 'hint') continue;
      if (next.role === 'user') break;
      answer = next.content || next.errorText || '';
      break;
    }
    list.push({ id: m.id, question: m.content, answer });
  }
  return list;
});

// 当前窗口对应的那一轮：视窗顶部往下一点的位置，落在哪一轮就点亮哪一个月相
const activeTurnId = ref<number | null>(null);
const hoverTurnId = ref<number | null>(null);

/** 月相轨道上限：当前轮 + 上下各最多 3 轮，共 7 个 */
const MAX_VISIBLE_TICKS = 7;

/** 当前轮在全部轮次里的下标；未定位到具体轮次时为 -1 */
const activeTurnIndex = computed(() =>
  turns.value.findIndex((t) => t.id === activeTurnId.value)
);

const visibleStart = computed(() => {
  const n = turns.value.length;
  const idx = activeTurnIndex.value;
  if (idx < 0) return 0;
  const half = Math.floor(MAX_VISIBLE_TICKS / 2);
  // 贴到首/尾时反向补齐，保证总数够时永远是 7 个轨道
  return Math.min(Math.max(idx - half, 0), Math.max(0, n - MAX_VISIBLE_TICKS));
});

/**
 * 月相：以当前视口那轮为满月，按与它的距离取相位。
 * 上方（更早）依次盈凸 → 上弦 → 蛾眉，下方（更晚）依次亏凸 → 下弦 → 残月。
 * 距离超过 3 轮的统一取最极端的蛾眉/残月，保证贴边时也能凑满 7 个轨道。
 */
function moonPhase(absoluteIndex: number): string {
  const base = activeTurnIndex.value;
  if (base < 0) return 'is-new';
  const offset = absoluteIndex - base;
  if (offset <= -3) return 'is-waxing-crescent';
  if (offset >= 3) return 'is-waning-crescent';
  switch (offset) {
    case 0: return 'is-full';
    case -1: return 'is-waxing-gibbous';
    case -2: return 'is-first-quarter';
    case 1: return 'is-waning-gibbous';
    case 2: return 'is-last-quarter';
    default: return 'is-new';
  }
}

/** 实际渲染的轨道段：总数够时固定 7 个，贴首/尾也补齐，停在最新时仍有 7 个 */
const visibleTurns = computed(() =>
  turns.value.slice(visibleStart.value, visibleStart.value + MAX_VISIBLE_TICKS)
);

const hoveredTurn = computed(() => turns.value.find((t) => t.id === hoverTurnId.value) || null);

/** 悬停卡片对应的条纹在可见段里的位置；已滚出可见段时返回 -1，不显示卡片 */
const hoveredIndex = computed(() => visibleTurns.value.findIndex((t) => t.id === hoverTurnId.value));

/** 悬停卡片的纵向位置：按条纹在可见段里的序号等比映射到导航栏高度 */
const tipTop = computed(() => {
  const n = visibleTurns.value.length;
  const i = hoveredIndex.value;
  if (n <= 1 || i < 0) return '50%';
  return `${(i / (n - 1)) * 100}%`;
});

// 窗口滚动导致可见段变化时，之前悬停的条纹可能已不在列表里，顺手清掉悬停态
watch(visibleStart, () => {
  hoverTurnId.value = null;
});

function questionText(text: string): string {
  return text.replace(/\s+/g, ' ').trim();
}

function answerExcerpt(answer: string): string {
  const flat = answer.replace(/\s+/g, ' ').trim();
  if (!flat) return '（这一轮还没有回答）';
  return flat.length > 120 ? flat.slice(0, 120) + '…' : flat;
}

/** 消息 id → 数组下标，虚拟化下用它把轮次映射到高度缓存偏移 */
const messageIndexById = computed(() => {
  const map = new Map<number, number>();
  chat.messages.forEach((m, i) => map.set(m.id, i));
  return map;
});

/** 计算当前视窗对应哪一轮；消息按顺序排列，遇到第一条高于阈值的即可停止 */
function updateActiveTurn() {
  const el = messagesEl.value;
  const list = turns.value;
  if (!el || list.length === 0) {
    activeTurnId.value = null;
    return;
  }
  // 滚到最底部时直接锁定最后一轮：最后一问如果离视窗顶部不足 90px（回答很短），
  // 按阈值判断会误判成倒数第二轮，表现就是"拉到底了导航还停在倒数第二个"。
  if (el.scrollHeight - el.scrollTop - el.clientHeight <= 4) {
    activeTurnId.value = list[list.length - 1].id;
    return;
  }
  const threshold = el.scrollTop + 90;
  // P5-11-3：虚拟窗口下只有可视段在 DOM 里，改用高度缓存偏移判断，避免漏掉未渲染的轮次
  if (virtualEnabled.value) {
    let current = list[0].id;
    for (const t of list) {
      const idx = messageIndexById.value.get(t.id);
      if (idx == null) continue;
      if (virtualOffsetOfIndex(idx) <= threshold) current = t.id;
      else break;
    }
    activeTurnId.value = current;
    return;
  }
  const containerTop = el.getBoundingClientRect().top;
  let current = list[0].id;
  for (const t of list) {
    const node = el.querySelector<HTMLElement>(`[data-msg-id="${t.id}"]`);
    if (!node) continue;
    const top = node.getBoundingClientRect().top - containerTop + el.scrollTop;
    if (top <= threshold) current = t.id;
    else break;
  }
  activeTurnId.value = current;
}

/**
 * 点轨道：把该轮提问顶到会话区顶部。
 * 若点的是最新一轮、且它下面的内容不足以把提问顶到顶部，则直接回到最新消息。
 */
async function jumpToTurn(id: number) {
  const el = messagesEl.value;
  if (!el) return;
  const list = turns.value;
  const isLast = list.length > 0 && list[list.length - 1].id === id;
  if (isLast) {
    // 虚拟化下先让目标进入 DOM，才能量出真实偏移
    const idx = chat.messages.findIndex((m) => m.id === id);
    if (virtualEnabled.value && idx >= 0) {
      virtualScrollToIndex(idx);
      await nextTick();
    }
    const node = el.querySelector<HTMLElement>(`[data-msg-id="${id}"]`);
    if (node) {
      const offsetTop = node.getBoundingClientRect().top - el.getBoundingClientRect().top + el.scrollTop;
      // 下方剩余内容撑不满一屏 → 提问无法顶到顶部，直接回到底部
      if (el.scrollHeight - offsetTop <= el.clientHeight) {
        scrollToBottom();
        return;
      }
    }
  }
  void scrollToMessage(id, 'start');
}

// 消息条数变化（切会话 / 新发一轮）后重算当前位置；流式 chunk 只改内容不改条数，不重复计算
watch(() => chat.messages.length, () => nextTick(updateActiveTurn));
// 虚拟化下实测高度回填会改变偏移，同步刷新缩略导航高亮
watch(virtualLayoutVersion, () => nextTick(updateActiveTurn));

/** 平滑回到底部；按钮立刻收起来，不用等滚动动画结束 */
function scrollToBottom() {
  const el = messagesEl.value;
  if (!el) return;
  autoFollow.value = true;
  el.scrollTo({ top: el.scrollHeight, behavior: isReducedMotion() ? 'auto' : 'smooth' });
  showScrollBottom.value = false;
}

function onKeydown(e: KeyboardEvent) {
  // @ 引用面板打开时优先接管方向键 / Tab / Enter / Esc
  if (mentionOpen.value) {
    const count = mentionItems.value.length;
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      if (count) {
        const step = e.key === 'ArrowDown' ? 1 : -1;
        mentionIndex.value = (mentionIndex.value + step + count) % count;
      }
      return;
    }
    if (e.key === 'Tab') {
      e.preventDefault();
      const file = mentionItems.value[mentionIndex.value];
      if (file) selectMention(file);
      return;
    }
    if (e.key === 'Escape') {
      e.preventDefault();
      closeMention();
      return;
    }
    // 有候选时才拦截 Enter 插入文件；没有候选就按普通消息发送
    if (e.key === 'Enter' && !e.shiftKey && count) {
      e.preventDefault();
      selectMention(mentionItems.value[mentionIndex.value]);
      return;
    }
  }
  // 命令面板打开时接管方向键 / Tab / Enter / Esc，避免误发消息
  if (paletteVisible.value) {
    const count = matchedCommands.value.length;
    if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
      e.preventDefault();
      if (count) {
        const step = e.key === 'ArrowDown' ? 1 : -1;
        paletteIndex.value = (paletteIndex.value + step + count) % count;
      }
      return;
    }
    if (e.key === 'Tab') {
      e.preventDefault();
      const cmd = matchedCommands.value[paletteIndex.value];
      if (cmd) inputText.value = '/' + cmd.name + ' ';
      return;
    }
    if (e.key === 'Escape') {
      e.preventDefault();
      resetInput();
      return;
    }
    if (e.key === 'Enter' && !e.shiftKey) {
      e.preventDefault();
      // 没有匹配项时走统一解析，给出「未知命令」提示而不是静默无反应
      if (matchedCommands.value.length) runCommandAt(paletteIndex.value);
      else runSlashCommand(inputText.value);
      return;
    }
  }
  if (e.key === 'Enter' && !e.shiftKey) {
    e.preventDefault();
    onSend();
  }
}

// ——— P5-10：快捷键面板 + 读屏播报 ———
const shortcutsOpen = ref(false);
// /rules 斜杠命令打开的会话规则面板（SessionRulesDialog）
const rulesDialogVisible = ref(false);
const shortcutsPanelEl = ref<HTMLElement | null>(null);
const shortcutsCloseEl = ref<HTMLButtonElement | null>(null);
/** 打开前的焦点，关闭面板时归还；元素已卸载则回退到输入框 */
let shortcutReturnFocus: HTMLElement | null = null;
const shortcutList = [
  { label: '聚焦输入框', keys: ['Ctrl', 'K'] },
  { label: '连续按两次停止生成', keys: ['Esc', 'Esc'] },
  { label: '批准当前审批', keys: ['A'] },
  { label: '拒绝当前审批', keys: ['D'] },
  { label: '切换待审批', keys: ['J', 'K'] },
  { label: '发送消息', keys: ['Enter'] },
  { label: '换行', keys: ['Shift', 'Enter'] },
  { label: '引用文件 / 资料 / 会话', keys: ['@'] },
  { label: '斜杠命令', keys: ['/'] },
  { label: '打开快捷键面板', keys: ['Ctrl', '/'] }
];

/** P5-10-4：打开时记住来源焦点，关闭时归还 */
function openShortcuts() {
  shortcutReturnFocus = document.activeElement as HTMLElement | null;
  shortcutsOpen.value = true;
  void nextTick(() => shortcutsCloseEl.value?.focus());
}

function closeShortcuts() {
  shortcutsOpen.value = false;
  const target = shortcutReturnFocus;
  shortcutReturnFocus = null;
  void nextTick(() => {
    if (target && document.contains(target)) target.focus();
    else inputEl.value?.focus();
  });
}

const liveAnnounce = ref('');
watch(
  () => chat.isProcessing,
  (busy) => {
    if (busy) liveAnnounce.value = '助手正在生成回答';
    else if (activeApprovals.value.length === 0) liveAnnounce.value = '回答已生成';
  }
);
watch(
  () => chat.streamStatus,
  (status) => {
    if (status === 'reconnecting') liveAnnounce.value = '连接中断，正在恢复未完成的内容';
    else if (status === 'recovered') liveAnnounce.value = '已从断点恢复内容';
    else if (status === 'interrupted') liveAnnounce.value = '连接中断，已保留已生成的内容';
  }
);
// P5-10-4：审批到达与清空只播报数量变化，不逐条打断
watch(
  () => activeApprovals.value.length,
  (count, prev) => {
    if (count > 0) liveAnnounce.value = `有 ${count} 项审批待确认，按 A 允许、D 拒绝、J/K 切换`;
    else if (prev) liveAnnounce.value = '审批已处理完';
  }
);

// Esc Esc 停止生成：500ms 内连按两次 Esc 才触发，避免误按打断；
// 弹窗打开时（Element Plus 用 Esc 关弹窗）或命令面板已消费该事件时不计数
let lastEscAt = 0;
function onGlobalKeydown(e: KeyboardEvent) {
  // 快捷键面板打开时 Tab 只在面板内循环，避免焦点跑到页面背景
  if (shortcutsOpen.value && e.key === 'Tab' && shortcutsPanelEl.value) {
    if (trapTabKey(shortcutsPanelEl.value, e)) return;
  }
  // Ctrl/Cmd+K：随时聚焦输入框（弹窗打开时让位给弹窗）
  if ((e.ctrlKey || e.metaKey) && (e.key === 'k' || e.key === 'K')) {
    const hasVisibleOverlay = Array.from(document.querySelectorAll<HTMLElement>('.el-overlay'))
      .some((el) => el.getClientRects().length > 0);
    if (hasVisibleOverlay) return;
    e.preventDefault();
    focusComposer();
    return;
  }
  // Ctrl/Cmd+/：查看快捷键
  if ((e.ctrlKey || e.metaKey) && e.key === '/') {
    e.preventDefault();
    if (shortcutsOpen.value) closeShortcuts();
    else openShortcuts();
    return;
  }
  if (e.key === 'Escape' && shortcutsOpen.value) {
    closeShortcuts();
    return;
  }
  // P5-10-2：J/K 在当前会话审批队列中移动；输入态或带修饰键时让给原行为
  if (!e.metaKey && !e.ctrlKey && !e.altKey && !isTypingTarget(e.target)) {
    const key = e.key.toLowerCase();
    if (key === 'j' || key === 'k') {
      if (!activeApprovals.value.length) return;
      e.preventDefault();
      moveApprovalSelection(key === 'j' ? 1 : -1);
      return;
    }
  }
  if (e.key !== 'Escape') return;
  if (e.defaultPrevented || document.querySelector('.el-overlay')) {
    lastEscAt = 0;
    return;
  }
  const now = Date.now();
  if (now - lastEscAt < 500 && chat.isProcessing) {
    chat.stopGenerating();
    lastEscAt = 0;
  } else {
    lastEscAt = now;
  }
}

onMounted(() => {
  window.addEventListener('keydown', onGlobalKeydown);
  // 拖拽上传：拦掉输入框以外的文件投放，避免窗口直接打开文件而不是留在应用内
  window.addEventListener('dragenter', preventStrayFileDrop);
  window.addEventListener('dragover', preventStrayFileDrop);
  window.addEventListener('drop', preventStrayFileDrop);
  // 首屏回填的草稿可能是多行，等 DOM 就绪后按内容撑高输入框
  if (inputText.value) nextTick(resizeInput);
  // 搜索命中时可能从别的页面跳进对话页，等本页挂载后补一次定位
  scrollToFocusedMessage();
  // 首屏已有历史时，先算出右侧缩略导航的当前位置
  nextTick(updateActiveTurn);
  // P5-14：恢复当前会话的任务交付视图（刷新后由后端重建）
  if (hasLocalWorkspace.value) void chat.fetchChangeSet();
});

onUnmounted(() => {
  window.removeEventListener('keydown', onGlobalKeydown);
  window.removeEventListener('dragenter', preventStrayFileDrop);
  window.removeEventListener('dragover', preventStrayFileDrop);
  window.removeEventListener('drop', preventStrayFileDrop);
  if (streamNoticeTimer) window.clearTimeout(streamNoticeTimer);
  if (approvalFlashTimer) window.clearTimeout(approvalFlashTimer);
});

function autoResize(e: Event) {
  const el = e.target as HTMLTextAreaElement;
  el.style.height = 'auto';
  el.style.height = Math.min(el.scrollHeight, 140) + 'px';
  updateMention(el);
}

async function onSend() {
  const raw = inputText.value;
  // agent 正在等回答：输入框内容作为本次决策询问的回答，而不是新消息
  const pendingQuestion = chat.pendingUserQuestion;
  if (pendingQuestion) {
    const answer = raw.trim();
    if (!answer) return; // 空输入不下发，选完选项可直接点卡片里的提交
    const key = draftKey.value;
    inputText.value = '';
    closeMention();
    if (inputEl.value) inputEl.value.style.height = 'auto';
    try {
      await chat.answerUserQuestion(pendingQuestion.runId, pendingQuestion.questionId, [], answer);
      chat.clearDraftChips(key);
    } catch (e) {
      inputText.value = answer; // 失败恢复草稿，避免用户白打
      ElMessage.error('回答提交失败，请重试');
    }
    inputEl.value?.focus();
    return;
  }
  // 斜杠命令不发给模型，本地执行；生成中也允许切换模型 / 查看帮助
  if (raw.trim().startsWith('/')) {
    runSlashCommand(raw);
    return;
  }
  // 未配置模型服务：保留输入框，发送时引导去配置，避免用户输入后才被莫名拦下
  if (modelsLoaded.value && modelOptions.value.length === 0) {
    if (raw.trim()) {
      ElMessage.warning('先配置模型服务，再开始任务');
      goConfigureModel();
    }
    return;
  }
  // 生成中再按发送：给出明确提示，而不是静默吞掉（草稿仍保留在输入框里）
  if (chat.isProcessing) {
    ElMessage.info('正在生成回答，请稍候；连按两下 Esc 可停止');
    return;
  }
  const text = raw;
  // 先把当前草稿键记下来：发送成功后该键的草稿与未发送附件都要清掉
  const key = draftKey.value;
  inputText.value = '';
  closeMention();
  if (inputEl.value) inputEl.value.style.height = 'auto';
  await chat.sendMessage(text);
  chat.clearDraftChips(key);
  inputEl.value?.focus();
}

function onFileChange(e: Event) {
  const input = e.target as HTMLInputElement;
  const file = input.files?.[0];
  input.value = '';
  if (!file) return;
  // 上传成功后才落盘：附件 id 由后端生成，刷新后凭 id 继续发送；
  // 用上传发起时的键，避免上传途中切会话导致存到别人的草稿里
  const key = draftKey.value;
  void chat.uploadAttachment(file).then(() => chat.saveDraftChips(key));
}

/** 移除附件 chip 时同步更新持久化记录，避免刷新后"已移除的附件"又回来 */
function removeChip(key: string) {
  chat.removeChip(key);
  chat.saveDraftChips(draftKey.value);
}

// ——— 拖拽文件到输入框上传 ———
/** 是否正处于「文件拖到输入框上方」的状态 */
const dragActive = ref(false);
/** 进出子元素会反复触发 dragenter/dragleave，用深度计数判断是否真的离开输入框 */
let dragDepth = 0;

function hasFilePayload(e: DragEvent): boolean {
  return Array.from(e.dataTransfer?.types ?? []).includes('Files');
}

function onDragEnter(e: DragEvent) {
  // 只有拖文件才拦默认行为：拖选中的文字仍可正常落入输入框
  if (!hasFilePayload(e)) return;
  e.preventDefault();
  dragDepth += 1;
  dragActive.value = true;
}

function onDragOver(e: DragEvent) {
  if (!hasFilePayload(e)) return;
  e.preventDefault();
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy';
}

function onDragLeave() {
  dragDepth = Math.max(0, dragDepth - 1);
  if (dragDepth === 0) dragActive.value = false;
}

async function onDrop(e: DragEvent) {
  dragDepth = 0;
  dragActive.value = false;
  if (!hasFilePayload(e)) return;
  e.preventDefault();
  const files = Array.from(e.dataTransfer?.files ?? []);
  if (!files.length) return;
  // 一次拖多个文件时逐个上传；用发起时的草稿键，避免上传途中切会话串到别的会话
  const key = draftKey.value;
  for (const file of files) await chat.uploadAttachment(file);
  chat.saveDraftChips(key);
}

/** 文件丢在输入框以外时，阻止浏览器默认的「直接用窗口打开该文件」行为 */
function preventStrayFileDrop(e: DragEvent) {
  if (e.defaultPrevented || !hasFilePayload(e)) return;
  e.preventDefault();
}
</script>

<style scoped>
.chat-page {
    padding: 0;
}

.chat-pill {
    display: inline-flex;
    align-items: center;
    gap: 5px;
    padding: 4px 9px;
    border: 1px solid var(--border);
    border-radius: var(--radius-pill);
    color: var(--text-secondary);
    font-size: var(--fs-xs);
    white-space: nowrap;
    cursor: default;
}

/* 可切换参数：整颗胶囊就是下拉触发器 */
.pill-dropdown {
    display: inline-flex;
    align-items: center;
}

.pill-dropdown :deep(.el-dropdown) {
    display: inline-flex;
}

.chat-pill-btn {
    cursor: pointer;
    text-decoration: none;
    transition: all var(--dur-fast);
}
.chat-pill-btn:hover {
    color: var(--text);
    border-color: var(--primary);
}

/* 联网搜索开启态已移除（2026-11-25 下线聊天页入口） */

.pill-chevron {
    opacity: 0.6;
}

.chat-body {
    flex: 1;
    display: flex;
    min-height: 0;
    position: relative;
}

.chat-main {
    flex: 1;
    display: flex;
    flex-direction: column;
    min-width: 0;
    min-height: 0;
    /* 「回到底部」按钮以对话区为定位基准，浮在输入栏上方 */
    position: relative;
}

/* 消息区 + 右侧缩略导航：导航以本区域为定位基准，输入栏变高也不会压到它 */
.messages-zone {
    flex: 1;
    display: flex;
    min-height: 0;
    position: relative;
}

/* 回到底部：圆形按钮，压在输入栏上方的右下角 */
.scroll-bottom-btn {
    position: absolute;
    right: 24px;
    bottom: 124px;
    z-index: 5;
    width: 36px;
    height: 36px;
    display: flex;
    align-items: center;
    justify-content: center;
    border: 1px solid var(--border);
    border-radius: 50%;
    background: var(--overlay-bg);
    backdrop-filter: var(--overlay-blur);
    color: var(--text);
    box-shadow: var(--shadow-overlay);
    cursor: pointer;
    transition: transform 0.15s ease, background 0.15s ease;
}

.scroll-bottom-btn:hover {
    background: var(--surface-hover);
    transform: translateY(-2px);
}

.scroll-bottom-btn:focus-visible {
    outline: 2px solid var(--primary);
    outline-offset: 2px;
}

/* ===== 会话缩略导航：右侧竖排月相，一轮对话一个 ===== */
/* 槽位从消息区顶部固定起点向下排列，不随轨道数量整体移动；
   最多同时 7 个轨道，当前视口那轮为满月，向上走盈凸→上弦→蛾眉，向下走亏凸→下弦→残月 */
.turn-minimap {
    --moon-lit: var(--primary);
    --moon-dark: color-mix(in srgb, var(--text) 14%, var(--surface-2));
    position: absolute;
    top: 24px;
    /* 让开消息区右侧的滚动条，避免轨道压住滚动条 */
    right: 16px;
    z-index: 4;
    display: flex;
    flex-direction: column;
    align-items: center;
    gap: 2px;
}

/* 点击/悬停判定区：12x12，比月相大一圈，好瞄准 */
.turn-tick {
    flex: 0 0 12px;
    width: 12px;
    display: flex;
    align-items: center;
    justify-content: center;
    padding: 0;
    border: none;
    background: none;
    cursor: pointer;
}

/* 单色月相：7px 圆盘，亮面跟随主题色，暗面比背景略亮以便看见轨道 */
.moon {
    width: 7px;
    height: 7px;
    border-radius: 50%;
    background: var(--moon-dark);
    transition: transform 0.15s ease, box-shadow 0.15s ease;
}

.turn-tick:hover .moon,
.turn-tick.hovered .moon { transform: scale(1.2); }
.turn-tick.active .moon { transform: scale(1.3); }

/* 满月：当前视口所在轮 */
.moon.is-full {
    background: var(--moon-lit);
    box-shadow: 0 0 3px color-mix(in srgb, var(--moon-lit) 55%, transparent);
}
/* 盈凸月：更早一轮，右侧大半亮 */
.moon.is-waxing-gibbous {
    background: var(--moon-lit);
    box-shadow: inset 2px 0 0 0 var(--moon-dark);
}
/* 上弦月：更早两轮，右半亮 */
.moon.is-first-quarter {
    background: linear-gradient(90deg, var(--moon-dark) 0 50%, var(--moon-lit) 50% 100%);
}
/* 蛾眉月：更早三轮，右侧只留细亮边 */
.moon.is-waxing-crescent {
    background: var(--moon-dark);
    box-shadow: inset -2px 0 0 0 var(--moon-lit);
}
/* 亏凸月：更晚一轮，左侧大半亮 */
.moon.is-waning-gibbous {
    background: var(--moon-lit);
    box-shadow: inset -2px 0 0 0 var(--moon-dark);
}
/* 下弦月：更晚两轮，左半亮 */
.moon.is-last-quarter {
    background: linear-gradient(90deg, var(--moon-lit) 0 50%, var(--moon-dark) 50% 100%);
}
/* 残月：更晚三轮，左侧只留细亮边 */
.moon.is-waning-crescent {
    background: var(--moon-dark);
    box-shadow: inset 2px 0 0 0 var(--moon-lit);
}

/* 悬停卡片：问题加粗在上，下面截取开头一段回答；不拦截鼠标，避免来回闪烁 */
.turn-tip {
    position: absolute;
    right: 36px;
    top: clamp(18px, var(--tip-top), calc(100% - 18px));
    transform: translateY(-50%);
    width: 280px;
    padding: 10px 12px;
    border: 1px solid var(--border);
    border-radius: var(--radius-md);
    background: var(--surface);
    box-shadow: var(--shadow-overlay);
    pointer-events: none;
}

.turn-tip-q {
    display: -webkit-box;
    overflow: hidden;
    color: var(--text);
    font-size: var(--fs-sm);
    font-weight: 700;
    line-height: 1.45;
    -webkit-line-clamp: 2;
    -webkit-box-orient: vertical;
}

.turn-tip-a {
    display: -webkit-box;
    margin-top: 4px;
    overflow: hidden;
    color: var(--text-secondary);
    font-size: var(--fs-xs);
    line-height: 1.5;
    -webkit-line-clamp: 3;
    -webkit-box-orient: vertical;
}

.chip-file {
    display: inline-flex;
    align-items: center;
    gap: 4px;
}

/* 桌宠输入区：桌宠在对话区内自由拖动，输入气泡锚定在它旁边；
   底部只预留高度给待审查入口、审批卡与选择卡，它们不跟随桌宠移动 */
.composer-area {
    display: flex;
    align-items: flex-end;
    justify-content: flex-start;
    gap: 12px;
    flex-shrink: 0;
    box-sizing: border-box;
    min-width: 0;
    min-height: 118px;
    padding: 12px 20px 10px;
}

.composer-area .review-dock {
    display: flex;
    align-items: flex-end;
    flex: 0 1 auto;
    width: fit-content;
    min-width: 0;
    max-width: 100%;
}

.chat-main button.pet-dock {
    position: absolute;
    z-index: 8;
    margin: 0;
}

.composer-bubble {
    position: absolute;
    z-index: 7;
    display: flex;
    flex-direction: column;
    gap: 8px;
    box-sizing: border-box;
    min-width: 0;
    min-height: 96px;
    padding: 10px 12px;
    border: none;
    border-radius: var(--radius-bubble) var(--radius-bubble) var(--radius-bubble) var(--radius-md);
    background: var(--bg-app);
    box-shadow: var(--shadow-pop);
}

.composer-bubble.is-right {
    border-radius: var(--radius-bubble) var(--radius-bubble) var(--radius-md) var(--radius-bubble);
}

.composer-bubble.is-above {
    border-radius: var(--radius-bubble);
}

/* 小尖尖由脚本按桌宠中心实时定位：气泡变宽变高或桌宠移动时都指向桌宠 */
.composer-bubble::before {
    content: '';
    position: absolute;
    right: -6px;
    top: var(--bubble-tail-y);
    width: 14px;
    height: 14px;
    border-radius: var(--radius-xs);
    background: var(--bg-app);
    transform: translateY(-50%) rotate(45deg);
    pointer-events: none;
}

.composer-bubble.is-right::before {
    right: auto;
    left: -6px;
}

.composer-bubble.is-above::before {
    right: auto;
    left: var(--bubble-tail-x);
    top: auto;
    bottom: -6px;
    transform: translateX(-50%) rotate(45deg);
}

.composer-bubble.is-above.is-below::before {
    bottom: auto;
    top: -6px;
}

.composer-bubble .input-bar-row-top,
.composer-bubble .input-wrapper,
.composer-bubble .input-bar-row-bottom,
.composer-bubble .input-bar-footer {
    min-width: 0;
}

.composer-bubble .input-bar-row-top { flex: 1; }
.composer-bubble .input-wrapper { flex: 1; }

/* 输入区无边框无焦点框，读起来像气泡本身在说话 */
.composer-bubble textarea,
.composer-bubble textarea:focus,
.composer-bubble textarea:focus-visible {
    box-sizing: border-box;
    flex: 1;
    width: 100%;
    min-width: 0;
    min-height: 40px;
    max-height: 140px;
    padding: 8px 10px;
    border: none;
    border-radius: 0;
    outline: none;
    box-shadow: none;
    background: transparent;
    resize: none;
    color: var(--text);
    font-family: inherit;
    font-size: var(--fs-base);
    line-height: 1.5;
}

/* 手动拉高气泡时：输入区填满剩余空间，超出内部滚动 */
.composer-bubble.has-fixed-height .input-bar-row-top {
    flex: 1;
    min-height: 0;
    align-items: stretch;
}

.composer-bubble.has-fixed-height .input-wrapper {
    display: flex;
    flex-direction: column;
    flex: 1;
    min-height: 0;
}

.composer-bubble.has-fixed-height textarea {
    min-height: 0;
    max-height: none;
    height: auto !important;
    overflow-y: auto;
}

/* 气泡外角拖拽手柄：悬停时显现三颗小点，双击恢复默认尺寸 */
.composer-resize-grip {
    position: absolute;
    z-index: 3;
    width: 18px;
    height: 18px;
    padding: 0;
    border: none;
    background: transparent;
    opacity: 0;
    cursor: nwse-resize;
    transition: opacity var(--dur-fast);
}

.composer-bubble:hover .composer-resize-grip,
.composer-resize-grip:focus-visible {
    opacity: .7;
}

.composer-resize-grip::after {
    content: '';
    position: absolute;
    width: 3px;
    height: 3px;
    border-radius: 50%;
    background: var(--text-tertiary);
    box-shadow: 4px 4px 0 var(--text-tertiary), 8px 8px 0 var(--text-tertiary);
}

.composer-resize-grip.is-top-left { top: 5px; left: 5px; cursor: nwse-resize; }
.composer-resize-grip.is-top-left::after { top: 2px; left: 2px; }
.composer-resize-grip.is-top-right { top: 5px; right: 5px; cursor: nesw-resize; }
.composer-resize-grip.is-top-right::after { top: 2px; right: 2px; transform: scaleX(-1); }
.composer-resize-grip.is-bottom-left { bottom: 5px; left: 5px; cursor: nesw-resize; }
.composer-resize-grip.is-bottom-left::after { bottom: 2px; left: 2px; transform: scaleY(-1); }
.composer-resize-grip.is-bottom-right { bottom: 5px; right: 5px; cursor: nwse-resize; }
.composer-resize-grip.is-bottom-right::after { bottom: 2px; right: 2px; transform: scale(-1); }

.composer-bubble .input-bar-footer {
    width: 100%;
    flex-wrap: nowrap;
    gap: 2px;
    overflow: visible;
}

.composer-bubble .input-bar-footer .chat-pill {
    min-width: 0;
    padding: 3px 5px;
    overflow: hidden;
    border: none;
    border-radius: var(--radius-sm);
    background: transparent;
    text-overflow: ellipsis;
    transition: background var(--dur-fast), color var(--dur-fast);
}

.composer-bubble .input-bar-footer .chat-pill:hover {
    border: none;
    background: var(--surface-hover);
    color: var(--text);
}

.composer-bubble .input-bar-footer .pill-chevron {
    display: inline-flex;
    flex-shrink: 0;
    opacity: .6;
}

.composer-bubble .input-bar-footer .model-picker {
    flex: 1 1 auto;
    min-width: 0;
}

.composer-bubble .input-bar-footer .model-picker.needs-setup {
    color: var(--primary);
    font-weight: 600;
}

.composer-bubble .input-bar-footer .model-picker.chat-pill,
.composer-bubble .input-bar-footer .model-picker .chat-pill {
    max-width: 100%;
}

.composer-bubble .input-bar-footer > .pill-dropdown:not(.model-picker) { flex-shrink: 0; }

.composer-bubble .input-bar-footer .btn-attach.btn-mini {
    min-width: 0;
    height: 26px;
    padding: 3px 5px;
    gap: 3px;
    flex-shrink: 0;
    border: none;
    border-radius: var(--radius-md);
    background: transparent;
    color: var(--text-secondary);
}

.composer-bubble .input-bar-footer .btn-attach.btn-mini:hover {
    border: none;
    background: var(--surface-hover);
    color: var(--text);
}

.composer-bubble .input-bar-footer .btn-send.btn-mini,
.composer-bubble .input-bar-footer .btn-stop.btn-mini {
    height: 26px;
    min-width: 28px;
    padding: 4px 6px;
    flex-shrink: 0;
    border-radius: var(--radius-md);
}

/* 命令 / @ 引用弹出面板：浮在输入框上方（含附件区），不挤动消息列表 */
.input-wrapper {
    position: relative;
}

/* 拖拽文件到输入框：整块虚线高亮 + 居中提示；pointer-events 穿透，避免打断拖拽事件 */
.drop-overlay {
    position: absolute;
    inset: 0;
    z-index: 20;
    display: flex;
    align-items: center;
    justify-content: center;
    gap: 6px;
    border: 1px dashed var(--primary);
    border-radius: var(--radius-md);
    background: color-mix(in srgb, var(--primary) 10%, var(--surface));
    color: var(--primary);
    font-size: var(--fs-sm);
    pointer-events: none;
}

.pop-palette {
    position: absolute;
    left: 0;
    right: 0;
    bottom: calc(100% + 8px);
    max-height: 268px;
    overflow-y: auto;
    padding: 4px;
    border: 1px solid color-mix(in srgb, var(--border) 72%, transparent);
    border-radius: var(--radius-lg);
    /* 毛玻璃浮层：半透明 + 背景模糊，与 Element Plus 下拉/弹窗同一套令牌 */
    background: var(--overlay-bg);
    backdrop-filter: var(--overlay-blur);
    -webkit-backdrop-filter: var(--overlay-blur);
    box-shadow: var(--shadow-overlay);
    z-index: 30;
}

.pop-head {
    display: flex;
    align-items: center;
    gap: 5px;
    padding: 4px 8px 6px;
    color: var(--text-secondary);
    font-size: var(--fs-xs);
}

.pop-tip {
    margin-left: auto;
    opacity: 0.6;
}

.pop-item {
    display: flex;
    align-items: center;
    gap: var(--space-2);
    width: 100%;
    padding: 7px 8px;
    border: none;
    border-radius: var(--radius-sm);
    background: none;
    color: var(--text);
    font-family: inherit;
    font-size: var(--fs-base);
    text-align: left;
    cursor: pointer;
    transition: background var(--dur-fast);
}

.pop-item.active {
    background: var(--surface-hover);
}

.pop-icon {
    display: inline-flex;
    color: var(--text-secondary);
}

.pop-item.active .pop-icon {
    color: var(--primary);
}

.pop-name {
    flex-shrink: 0;
    min-width: 62px;
    color: var(--primary);
    font-weight: 600;
}

/* 文件名优先展示，长路径从尾部省略；pop-desc 与 pop-name 共用同一行宽度 */
.mention-name {
    flex-shrink: 0;
    max-width: 45%;
    overflow: hidden;
    font-weight: 600;
    text-overflow: ellipsis;
    white-space: nowrap;
}

/* 资料条目的小标签，和文件条目区分开 */
.pop-tag {
    flex-shrink: 0;
    padding: 0 6px;
    border-radius: var(--radius-sm);
    background: color-mix(in srgb, var(--primary) 14%, transparent);
    color: var(--primary);
    font-size: var(--fs-xs);
    line-height: 18px;
}

.pop-desc {
    overflow: hidden;
    color: var(--text-secondary);
    font-size: var(--fs-sm);
    text-overflow: ellipsis;
    white-space: nowrap;
}

.pop-empty {
    padding: 10px 8px;
    color: var(--text-secondary);
    font-size: var(--fs-sm);
}

.btn-attach {
    display: inline-flex;
    align-items: center;
    justify-content: center;
}

.btn-send,
.btn-stop {
    display: inline-flex;
    align-items: center;
    gap: 6px;
}

/* P5-10：快捷键面板 */
.shortcuts-mask {
    position: fixed;
    inset: 0;
    z-index: 2600;
    display: flex;
    align-items: center;
    justify-content: center;
    background: rgb(0 0 0 / 32%);
}
.shortcuts-panel {
    width: min(380px, 90vw);
    padding: 14px 16px 10px;
    border: 1px solid var(--border);
    border-radius: var(--radius-lg);
    background: var(--surface);
    box-shadow: var(--shadow-lg);
    color: var(--text);
    font-size: var(--fs-sm);
}
.shortcuts-head {
    display: flex;
    align-items: center;
    justify-content: space-between;
    margin-bottom: 8px;
    font-weight: 600;
}
.shortcuts-close {
    border: none;
    background: transparent;
    color: var(--text-secondary);
    font-size: var(--fs-lg);
    line-height: 1;
    cursor: pointer;
}
.shortcuts-row {
    display: flex;
    align-items: center;
    justify-content: space-between;
    gap: 12px;
    padding: 6px 0;
    border-top: 1px solid var(--border);
}
.shortcuts-label { color: var(--text-secondary); }
.shortcuts-keys { display: inline-flex; gap: 4px; }
.shortcuts-keys kbd {
    min-width: 20px;
    padding: 1px 6px;
    border: 1px solid var(--border);
    border-bottom-width: 2px;
    border-radius: var(--radius-xs);
    background: var(--surface-2);
    color: var(--text);
    font-family: inherit;
    font-size: var(--fs-xs);
    text-align: center;
}
/* 空态：保留金月标识，按是否已打开项目给引导或仓库感知提示 */
.chat-empty {
    flex: 1;
    display: flex;
    flex-direction: column;
    align-items: center;
    justify-content: center;
    gap: 14px;
    padding: 0 24px 8vh;
    text-align: center;
    color: var(--text);
}
/* 空态标识跟随主题主色，品牌金只留给桌宠 */
.chat-empty-mark {
    display: inline-flex;
    color: var(--primary);
    filter: drop-shadow(0 0 16px color-mix(in srgb, var(--primary) 24%, transparent));
}
.chat-empty-title {
    margin: 0;
    font-size: var(--fs-lg);
    font-weight: 600;
    color: var(--text);
    letter-spacing: .01em;
}
.chat-empty-desc {
    margin: -6px 0 0;
    max-width: 420px;
    color: var(--text-secondary);
    font-size: var(--fs-sm);
    line-height: var(--lh-base);
}
.chat-empty-cta {
    display: inline-flex;
    align-items: center;
    gap: 6px;
    height: 36px;
    padding: 0 16px;
    margin-top: 2px;
    border: 1px solid transparent;
    border-radius: var(--radius-md);
    background: var(--primary-strong);
    color: var(--on-primary);
    font-family: inherit;
    font-size: var(--fs-sm);
    font-weight: 600;
    cursor: pointer;
    box-shadow: var(--shadow);
    transition: background var(--dur-fast), transform var(--dur-fast);
}
.chat-empty-cta:hover:not(:disabled) {
    background: var(--primary-hover);
}
.chat-empty-cta:active:not(:disabled) {
    transform: translateY(1px);
}
.chat-empty-cta:disabled {
    opacity: .65;
    cursor: default;
}
.chat-empty-cta:focus-visible {
    outline: none;
    box-shadow: var(--focus-ring);
}
.chat-empty-hints {
    display: flex;
    flex-wrap: wrap;
    justify-content: center;
    gap: 8px;
    max-width: 560px;
    margin-top: 2px;
}
.chat-empty-hint {
    padding: 7px 12px;
    border: 1px solid var(--border);
    border-radius: var(--radius-pill);
    background: var(--surface);
    color: var(--text-secondary);
    font-family: inherit;
    font-size: var(--fs-sm);
    cursor: pointer;
    transition: border-color var(--dur-fast), color var(--dur-fast), background var(--dur-fast);
}
.chat-empty-hint:hover {
    border-color: color-mix(in srgb, var(--primary) 42%, var(--border));
    background: var(--surface-hover);
    color: var(--text);
}
.chat-empty-hint:focus-visible {
    outline: none;
    box-shadow: var(--focus-ring);
}
.chat-empty-config {
    margin-top: 2px;
    padding: 2px 4px;
    border: none;
    background: transparent;
    color: var(--primary);
    font-family: inherit;
    font-size: var(--fs-sm);
    cursor: pointer;
}
.chat-empty-config:hover {
    color: var(--primary-hover);
    text-decoration: underline;
}

/* 审批队列：Claude Code 式单行确认条，占据输入区上方的正常文档流，避免压住断线恢复提示条 */
.approval-queue {
    align-self: flex-start;
    margin: 0 20px 6px;
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 6px;
    max-width: min(520px, calc(100% - 40px));
    pointer-events: none;
    transition: box-shadow .25s, background .25s;
}
.approval-queue > * {
    pointer-events: auto;
}
/* 新审批到达时只点亮最新一张卡片的外圈光环，不做整块橙色底板 */
.approval-queue.is-flashing .approval-card:last-child {
    box-shadow: 0 0 0 2px color-mix(in srgb, var(--warning) 28%, transparent), var(--shadow-pop);
}
.approval-queue-head {
    display: flex;
    align-items: center;
    gap: 8px;
    max-width: 100%;
    padding: 4px 10px;
    border: 1px solid var(--border);
    border-radius: var(--radius-pill);
    background: var(--surface);
    box-shadow: var(--shadow);
    font-size: var(--fs-xs);
    font-weight: 500;
    color: var(--text-secondary);
}
.approval-queue-shield {
    flex-shrink: 0;
    color: var(--warning);
}
/* P5-10-2：低风险批量允许入口，只影响白名单内的写/编辑审批 */
.approval-batch-btn {
    margin-left: 4px;
    padding: 1px 8px;
    font-size: var(--fs-xs);
    font-weight: 600;
    color: var(--primary);
    background: color-mix(in srgb, var(--primary) 10%, transparent);
    border: 1px solid color-mix(in srgb, var(--primary) 35%, transparent);
    border-radius: var(--radius-sm);
    cursor: pointer;
}
.approval-batch-btn:hover {
    background: color-mix(in srgb, var(--primary) 18%, transparent);
}
.approval-queue-body {
    display: flex;
    flex-direction: column;
    align-items: flex-start;
    gap: 6px;
    width: 100%;
    max-height: 42vh;
    overflow-y: auto;
    overflow-x: hidden;
    padding: 4px;
    margin: -4px;
}
.approval-queue-body :deep(.approval-card) {
    margin: 0;
}

/* 窄窗口：放到桌宠气泡上方并铺满可用宽度，避免与输入气泡争抢横向空间 */
@media (max-width: 720px) {
    .approval-queue {
        align-self: stretch;
        margin: 0 16px 6px;
        max-width: none;
    }
    .approval-queue-body {
        align-items: stretch;
    }
    .approval-queue-body :deep(.approval-card) {
        width: 100%;
    }
}
</style>
