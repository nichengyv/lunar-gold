<template>
  <button
    ref="faceEl"
    type="button"
    class="composer-face"
    :class="{ 'is-expanded': expanded, 'is-dragging': dragging }"
    :data-state="state"
    :style="{ '--gaze-x': gazeX + 'px', '--gaze-y': gazeY + 'px' }"
    :aria-label="ariaLabel"
    :aria-expanded="expanded"
    :aria-controls="expanded ? 'chat-composer-bubble' : undefined"
    :title="titleText"
    draggable="false"
    @click="emit('toggle')"
  >
    <span class="composer-face-eye composer-face-eye-left" aria-hidden="true"></span>
    <span class="composer-face-eye composer-face-eye-right" aria-hidden="true"></span>
  </button>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref } from 'vue';

/** 桌宠眼睛映射的任务状态：常态 / 运行中 / 等待确认 / 完成 / 出错 */
type PetState = 'idle' | 'running' | 'waiting' | 'done' | 'error';

const props = withDefaults(defineProps<{
  expanded: boolean;
  state?: PetState;
  dragging?: boolean;
}>(), {
  state: 'idle',
  dragging: false
});
const emit = defineEmits<{ toggle: [] }>();

const faceEl = ref<HTMLButtonElement>();
const gazeX = ref(0);
const gazeY = ref(0);
const MAX_GAZE = 4;

const ariaLabel = computed(() => (props.expanded ? '收起输入框' : '展开输入框'));
const titleText = computed(() => `${ariaLabel.value}（可按住拖动）`);

function followPointer(event: PointerEvent) {
  const rect = faceEl.value?.getBoundingClientRect();
  if (!rect) return;
  const dx = event.clientX - (rect.left + rect.width / 2);
  const dy = event.clientY - (rect.top + rect.height / 2);
  const distance = Math.hypot(dx, dy);
  if (!distance) {
    gazeX.value = 0;
    gazeY.value = 0;
    return;
  }
  const scale = Math.min(MAX_GAZE, distance / 12) / distance;
  gazeX.value = dx * scale;
  gazeY.value = dy * scale;
}

function resetGaze() {
  gazeX.value = 0;
  gazeY.value = 0;
}

onMounted(() => {
  window.addEventListener('pointermove', followPointer, { passive: true });
  window.addEventListener('blur', resetGaze);
});

onUnmounted(() => {
  window.removeEventListener('pointermove', followPointer);
  window.removeEventListener('blur', resetGaze);
});
</script>

<style scoped>
.composer-face {
    --pet-face: var(--brand-gold-face);
    --pet-face-hover: var(--brand-gold-hover);
    --pet-face-active: var(--brand-gold-active);
    --pet-ink: var(--brand-gold-ink);
    --pet-edge: color-mix(in srgb, var(--brand-gold-face) 72%, #7a4f0a);
    position: relative;
    display: block;
    flex: 0 0 48px;
    width: 48px;
    height: 48px;
    padding: 0;
    border: 1px solid var(--pet-edge);
    border-radius: 50%;
    background: var(--pet-face);
    box-shadow: 0 2px 6px rgb(0 0 0 / 14%);
    cursor: grab;
    user-select: none;
    touch-action: none;
    transition: background-color var(--dur-fast), transform var(--dur-fast), box-shadow var(--dur-fast);
}

.composer-face:hover {
    background: var(--pet-face-hover);
}

.composer-face:active {
    background: var(--pet-face-active);
}

.composer-face.is-dragging {
    cursor: grabbing;
    transform: scale(1.06);
    box-shadow: 0 8px 18px rgb(0 0 0 / 24%);
    transition: none;
}

.composer-face:focus-visible {
    outline: 2px solid var(--primary);
    outline-offset: 3px;
}

.composer-face-eye {
    position: absolute;
    top: 16px;
    width: 5px;
    height: 14px;
    border-radius: var(--radius-pill);
    background: var(--pet-ink);
    transform: translate(var(--gaze-x), var(--gaze-y));
    transition: transform 70ms linear, height var(--dur-fast), top var(--dur-fast), width var(--dur-fast);
    pointer-events: none;
}

.composer-face-eye-left { left: 13px; }
.composer-face-eye-right { right: 13px; }

/* 等待确认（审批 / 模型询问）：睁大眼 + 柔和呼吸光环 */
.composer-face[data-state="waiting"] .composer-face-eye {
    top: 14px;
    height: 17px;
}
.composer-face[data-state="waiting"] {
    animation: pet-wait 1.8s ease-in-out infinite;
}

/* 运行中：眯眼专注 + 轻微明暗呼吸 */
.composer-face[data-state="running"] .composer-face-eye {
    top: 18px;
    height: 10px;
}
.composer-face[data-state="running"] {
    animation: pet-work 1.4s ease-in-out infinite;
}

/* 完成：弯弯的笑眼 */
.composer-face[data-state="done"] .composer-face-eye {
    top: 20px;
    width: 8px;
    height: 4px;
    border-radius: 0 0 8px 8px;
    background: transparent;
    border-bottom: 2.5px solid var(--pet-ink);
}
.composer-face[data-state="done"] .composer-face-eye-left { left: 11px; }
.composer-face[data-state="done"] .composer-face-eye-right { right: 11px; }

/* 出错：眉毛倒八字式斜眼 */
.composer-face[data-state="error"] .composer-face-eye {
    top: 17px;
    height: 12px;
    width: 5px;
}
.composer-face[data-state="error"] .composer-face-eye-left {
    transform: translate(var(--gaze-x), var(--gaze-y)) rotate(32deg);
}
.composer-face[data-state="error"] .composer-face-eye-right {
    transform: translate(var(--gaze-x), var(--gaze-y)) rotate(-32deg);
}

@keyframes pet-wait {
    0%, 100% { box-shadow: 0 0 0 0 color-mix(in srgb, var(--brand-gold-face) 55%, transparent); }
    50% { box-shadow: 0 0 0 7px color-mix(in srgb, var(--brand-gold-face) 0%, transparent); }
}

@keyframes pet-work {
    0%, 100% { filter: brightness(1); }
    50% { filter: brightness(1.08); }
}

@media (prefers-reduced-motion: reduce) {
    .composer-face,
    .composer-face-eye { transition: none; }
    .composer-face[data-state="waiting"],
    .composer-face[data-state="running"] { animation: none; }
}
</style>
