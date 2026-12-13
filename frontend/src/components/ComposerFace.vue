<template>
  <button
    ref="faceEl"
    type="button"
    class="composer-face"
    :class="{ 'is-expanded': expanded }"
    :style="{ '--gaze-x': gazeX + 'px', '--gaze-y': gazeY + 'px' }"
    :aria-label="expanded ? '收起输入框' : '展开输入框'"
    :aria-expanded="expanded"
    :aria-controls="expanded ? 'chat-composer-bubble' : undefined"
    :title="expanded ? '收起输入框' : '展开输入框'"
    @click="emit('toggle')"
  >
    <span class="composer-face-eye composer-face-eye-left" aria-hidden="true"></span>
    <span class="composer-face-eye composer-face-eye-right" aria-hidden="true"></span>
  </button>
</template>

<script setup lang="ts">
import { onMounted, onUnmounted, ref } from 'vue';

defineProps<{ expanded: boolean }>();
const emit = defineEmits<{ toggle: [] }>();

const faceEl = ref<HTMLButtonElement>();
const gazeX = ref(0);
const gazeY = ref(0);
const MAX_GAZE = 4;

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
    position: relative;
    display: block;
    flex: 0 0 64px;
    width: 64px;
    height: 64px;
    padding: 0;
    border: 1px solid color-mix(in srgb, #f5a623 78%, #5b390b);
    border-radius: 50%;
    background: #f5a623;
    cursor: pointer;
    transition: background-color var(--dur-fast);
}

.composer-face:hover {
    background: #f7ae37;
}

.composer-face:active {
    background: #ee9d1c;
}

.composer-face:focus-visible {
    outline: 2px solid var(--primary);
    outline-offset: 3px;
}

.composer-face-eye {
    position: absolute;
    top: 21px;
    width: 7px;
    height: 20px;
    border-radius: var(--radius-pill);
    background: #3c2b16;
    transform: translate(var(--gaze-x), var(--gaze-y));
    transition: transform 70ms linear;
    pointer-events: none;
}

.composer-face-eye-left { left: 17px; }
.composer-face-eye-right { right: 17px; }

@media (prefers-reduced-motion: reduce) {
    .composer-face,
    .composer-face-eye { transition: none; }
}
</style>
