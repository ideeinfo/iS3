<script setup lang="ts">
import { computed, ref, shallowRef, watch } from 'vue'
import type { Scene } from '../tasks/analysisWorkflow'
import type { RasterFrame, RasterGrid } from '../../adapters/SceneEngineAdapter'
import { useWorkbench } from '../../workbench/context'
import { platformRasterSource } from '../../adapters/platformRasterSource'
import { depthHighlightTexture, rasterPosition, rasterTexture } from '../../adapters/rasterGrid'

const props = defineProps<{ scene: Scene; frame: string; highlight: boolean; coordinates?: [number, number]; raster?: RasterFrame; resultId?: string; depthHighlightM?: number }>()
const emit = defineEmits<{ frameReady: []; frameError: [] }>()
const { api, t } = useWorkbench()
const host = ref<HTMLDivElement>()
const grid = shallowRef<RasterGrid>()
const marker = computed(() => props.coordinates && grid.value ? rasterPosition(grid.value, props.coordinates) : undefined)
const status = ref<'loading' | 'ready' | 'unavailable'>('loading')

watch(() => [host.value, props.scene, props.frame, props.raster, props.depthHighlightM, props.resultId] as const,
  async ([element, scene, frame, raster, depthHighlightM, resultId], _old, clean) => {
    if (!element) return
    const controller = new AbortController()
    clean(() => controller.abort())
    status.value = 'loading'
    grid.value = undefined
    element.replaceChildren()
    try {
      if (!raster && !resultId) throw new Error('RESULT_UNBOUND')
      const data = raster ?? await platformRasterSource(api, scene, 0)({
        resultId: resultId!, gridVersion: scene.gridVersion, simulationTime: frame, conditionRules: [],
      }, controller.signal)
      if (controller.signal.aborted) return
      const canvas = rasterTexture(data)
      canvas.setAttribute('aria-label', raster ? t('水深栅格', 'Flood-depth raster') : t('实际 ASC 水深栅格', 'Source ASC depth raster'))
      if (depthHighlightM !== undefined) {
        const overlay = depthHighlightTexture(data.grid, depthHighlightM)
        overlay.setAttribute('aria-hidden', 'true')
        element.replaceChildren(canvas, overlay)
      } else element.replaceChildren(canvas)
      grid.value = data.grid
      status.value = 'ready'
      emit('frameReady')
    } catch {
      if (controller.signal.aborted) return
      status.value = 'unavailable'
      emit('frameError')
    }
  }, { immediate: true })
</script>

<template>
  <div class="flood-grid" :data-status="status">
    <div ref="host" class="flood-canvas"></div>
    <template v-if="highlight && status === 'ready'">
      <span v-if="marker" class="flood-marker" :style="{ left: marker.left + '%', top: marker.top + '%' }"
        :class="{ 'marker-left': marker.left > 50, 'marker-above': marker.top > 50 }">
        <span>{{ scene.objectId }}</span>
      </span>
      <span v-else class="marker-status" role="status">{{ coordinates
        ? t('对象位于栅格范围外', 'Object outside the raster') : t('对象坐标未登记', 'Object coordinates unavailable') }}</span>
    </template>
    <span v-if="status !== 'ready'" class="flood-status">{{ status === 'loading'
      ? t('正在读取栅格…', 'Reading raster…') : t('栅格暂不可用', 'Raster unavailable') }}</span>
  </div>
</template>

<style scoped>
.flood-grid { min-height: 148px; aspect-ratio: 600 / 400; position: relative; overflow: hidden; background: #10202d; border-radius: 6px; }
.flood-canvas { position: absolute; inset: 0; }
.flood-canvas :deep(canvas) { position: absolute; inset: 0; width: 100%; height: 100%; display: block; }
.flood-marker { position: absolute; width: 0; height: 0; }
.flood-marker::before { content: ''; position: absolute; width: 8px; height: 8px; transform: translate(-50%, -50%); border: 2px solid white; border-radius: 50%; background: var(--accent); }
.flood-marker span, .marker-status { position: absolute; padding: 2px 5px; font-size: var(--type-meta); color: var(--text); background: var(--panel); border-radius: 3px; }
.flood-marker span { left: 5px; top: 3px; white-space: nowrap; }
.flood-marker.marker-left span { left: auto; right: 5px; }
.flood-marker.marker-above span { top: auto; bottom: 3px; }
.marker-status { left: 6px; bottom: 6px; }
.flood-status { position: absolute; inset: 45% 0 auto; color: #edf7ff; text-align: center; font-size: 13px; }
</style>
