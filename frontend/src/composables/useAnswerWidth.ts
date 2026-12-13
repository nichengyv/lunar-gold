import { computed, ref } from 'vue';

export const ANSWER_WIDTH_MIN = 480;
export const ANSWER_WIDTH_MAX = 960;
const ANSWER_WIDTH_DEFAULT = 720;
const STORAGE_KEY = 'lunargold.chat-text-width';

function readStoredWidth(): number {
  try {
    const value = Number(localStorage.getItem(STORAGE_KEY));
    return Number.isFinite(value) && value > 0
      ? Math.min(ANSWER_WIDTH_MAX, Math.max(ANSWER_WIDTH_MIN, value))
      : ANSWER_WIDTH_DEFAULT;
  } catch {
    return ANSWER_WIDTH_DEFAULT;
  }
}

const answerWidth = ref(readStoredWidth());

function persistWidth() {
  try {
    localStorage.setItem(STORAGE_KEY, String(answerWidth.value));
  } catch {
    // 隐私模式下仍保留本次会话内的宽度，不阻断拖拽
  }
}

export function useAnswerWidth() {
  const answerStyle = computed(() => ({ '--chat-text-width': `${answerWidth.value}px` }));

  function setWidth(next: number, persist = true) {
    answerWidth.value = Math.round(Math.min(ANSWER_WIDTH_MAX, Math.max(ANSWER_WIDTH_MIN, next)));
    if (persist) persistWidth();
  }

  function startAnswerResize(event: PointerEvent) {
    if (event.button !== 0) return;
    event.preventDefault();
    const handle = event.currentTarget as HTMLElement;
    const container = handle.closest('.message')?.parentElement;
    if (!container) return;
    const style = getComputedStyle(container);
    const available = container.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
    const upper = Math.max(1, Math.min(ANSWER_WIDTH_MAX, Math.floor(available * 0.94)));
    const lower = Math.min(ANSWER_WIDTH_MIN, upper);
    const startX = event.clientX;
    const startWidth = Math.min(answerWidth.value, upper);
    // 左右两侧的把手都按「向外拖变宽」处理
    const side = handle.classList.contains('is-left') ? -1 : 1;

    function onMove(moveEvent: PointerEvent) {
      // 区域居中：任一侧拖 1px，左右边界各移动 0.5px，总宽变化 2px
      const next = Math.min(
        upper,
        Math.max(lower, startWidth + (moveEvent.clientX - startX) * 2 * side)
      );
      answerWidth.value = Math.round(next);
    }

    function onStop() {
      handle.removeEventListener('pointermove', onMove);
      handle.removeEventListener('pointerup', onStop);
      handle.removeEventListener('pointercancel', onStop);
      persistWidth();
    }

    handle.setPointerCapture(event.pointerId);
    handle.addEventListener('pointermove', onMove);
    handle.addEventListener('pointerup', onStop);
    handle.addEventListener('pointercancel', onStop);
  }

  function onAnswerResizeKeydown(event: KeyboardEvent) {
    if (event.key !== 'ArrowLeft' && event.key !== 'ArrowRight') return;
    event.preventDefault();
    const handle = event.currentTarget as HTMLElement;
    const outward = handle.classList.contains('is-left')
      ? event.key === 'ArrowLeft'
      : event.key === 'ArrowRight';
    setWidth(answerWidth.value + (outward ? 24 : -24));
  }

  return { answerWidth, answerStyle, startAnswerResize, onAnswerResizeKeydown };
}
