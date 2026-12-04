<script setup lang="ts">
import { computed, ref } from 'vue'
import { useWorkbench } from '../workbench/context'

const props = withDefaults(defineProps<{
  minScale?: number
  maxScale?: number
  hintZh?: string
  hintEn?: string
}>(), {
  minScale: 1,
  maxScale: 4,
})

const { t } = useWorkbench()
const scale = ref(1)
const panX = ref(0)
const panY = ref(0)
const dragging = ref(false)
let pointerId: number | undefined
let startX = 0
let startY = 0
let originX = 0
let originY = 0

const transformStyle = computed(() => ({
  transform: `translate(${panX.value.toFixed(1)}px, ${panY.value.toFixed(1)}px) scale(${scale.value.toFixed(3)})`,
}))

function clampScale(next: number) {
  return Math.max(props.minScale, Math.min(props.maxScale, next))
}

function zoomBy(factor: number) {
  const next = clampScale(Number((scale.value * factor).toFixed(3)))
  if (next <= 1.001) {
    scale.value = 1
    panX.value = 0
    panY.value = 0
  } else {
    scale.value = next
  }
}

function resetTransform() {
  scale.value = 1
  panX.value = 0
  panY.value = 0
}

function onWheel(event: WheelEvent) {
  event.preventDefault()
  zoomBy(event.deltaY < 0 ? 1.18 : 1 / 1.18)
}

function onPointerDown(event: PointerEvent) {
  if (event.button !== 0) return
  const target = event.target as HTMLElement | null
  if (target?.closest('button, a, input, select, .preview-no-drag')) return
  pointerId = event.pointerId
  dragging.value = true
  startX = event.clientX
  startY = event.clientY
  originX = panX.value
  originY = panY.value
  ;(event.currentTarget as HTMLElement).setPointerCapture(event.pointerId)
}

function onPointerMove(event: PointerEvent) {
  if (!dragging.value || event.pointerId !== pointerId) return
  panX.value = originX + (event.clientX - startX)
  panY.value = originY + (event.clientY - startY)
}

function onPointerUp(event: PointerEvent) {
  if (event.pointerId !== pointerId) return
  dragging.value = false
  pointerId = undefined
}

defineExpose({ resetTransform, zoomBy })
</script>

<template>
  <div
    class="interactive-preview-canvas"
    :class="{ dragging }"
    :data-scale="scale.toFixed(2)"
    data-testid="home-interactive-canvas"
    @wheel="onWheel"
    @pointerdown="onPointerDown"
    @pointermove="onPointerMove"
    @pointerup="onPointerUp"
    @pointercancel="onPointerUp"
  >
    <div class="preview-stage-layer" :style="transformStyle">
      <slot />
    </div>
    <div class="preview-zoom-controls preview-no-drag">
      <ElButton size="small" data-testid="preview-zoom-out" :disabled="scale <= minScale + 0.01"
        :aria-label="t('缩小视图', 'Zoom out')" @click="zoomBy(1 / 1.25)">−</ElButton>
      <ElButton size="small" data-testid="preview-zoom-in" :disabled="scale >= maxScale - 0.01"
        :aria-label="t('放大视图', 'Zoom in')" @click="zoomBy(1.25)">+</ElButton>
      <ElButton size="small" data-testid="preview-zoom-reset" @click="resetTransform">
        {{ Math.round(scale * 100) }}%
      </ElButton>
    </div>
    <slot name="overlay" />
    <span class="preview-gesture-hint preview-no-drag">
      {{ t(hintZh ?? '左键拖拽平移 · 滚轮缩放', hintEn ?? 'Drag to pan · Scroll to zoom') }}
    </span>
  </div>
</template>

<style scoped>
.interactive-preview-canvas {
  position: relative;
  width: 100%;
  height: 100%;
  overflow: hidden;
  cursor: grab;
  user-select: none;
  touch-action: none;
}
.interactive-preview-canvas.dragging { cursor: grabbing; }
.preview-stage-layer {
  position: absolute;
  inset: 0;
  transform-origin: center center;
  will-change: transform;
}
.preview-zoom-controls {
  position: absolute;
  top: 8px;
  right: 8px;
  z-index: 4;
  display: flex;
  gap: 4px;
}
.preview-zoom-controls .el-button { margin: 0; font-variant-numeric: tabular-nums; }
.preview-gesture-hint {
  position: absolute;
  top: 8px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 3;
  padding: 2px 8px;
  border-radius: 10px;
  font-size: 11px;
  color: var(--muted);
  background: color-mix(in srgb, var(--panel) 84%, transparent);
  border: 1px solid var(--line);
  pointer-events: none;
  white-space: nowrap;
}
@media (max-width: 720px) {
  .preview-gesture-hint { display: none; }
}
</style>
