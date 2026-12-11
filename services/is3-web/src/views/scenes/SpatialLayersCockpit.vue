<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElAlert, ElButton, ElCheckbox, ElSlider, ElTag } from 'element-plus'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import SpatialLayerViewport, { type SceneViewpoint, type SpatialLayerSpec } from './SpatialLayerViewport.vue'
import { activeSpatialScene, type SpatialSceneRef } from './spatialSceneSelection'

type Scene = components['schemas']['Scene']
type SceneVersionEntry = components['schemas']['SceneVersionEntry']

const { api, project, sessionKey, t } = useWorkbench()
const viewportRef = ref<InstanceType<typeof SpatialLayerViewport>>()

const scene = ref<Scene>()
const layers = ref<SpatialLayerSpec[]>([])
const viewpoints = ref<SceneViewpoint[]>([])
const loading = ref(false)
const errorMsg = ref('')

const activeSetupVersion = computed(() => project.setupState?.currentVersion ?? '—')
const extentBounds = computed<[number, number, number, number] | undefined>(() => {
  const doc = project.setupDocument as Record<string, unknown> | undefined
  const geo = doc?.geography as Record<string, unknown> | undefined
  const ext = geo?.extent as Record<string, unknown> | undefined
  const b = ext?.bounds
  return Array.isArray(b) && b.length === 4 && b.every(v => typeof v === 'number') ? b as [number, number, number, number] : undefined
})

async function loadActiveSpatialScene(signal: AbortSignal) {
  loading.value = true
  errorMsg.value = ''
  scene.value = undefined
  layers.value = []
  viewpoints.value = []
  try {
    const doc = project.setupDocument as Record<string, unknown> | undefined
    const refSpec = doc?.spatialScene as SpatialSceneRef | undefined
    const list = await api.json<SceneVersionEntry[]>('/scenes', { signal })
    const active = activeSpatialScene(list, refSpec)
    if (!active) return
    const loaded = await api.json<Scene>('/scenes/{sceneId}/versions/{version}', {
      params: { sceneId: active.sceneId, version: active.version }, signal,
    })
    if (signal.aborted) return
    scene.value = loaded
    layers.value = (loaded.spatialLayers ?? []).map(l => ({ ...l }))
    viewpoints.value = (loaded.viewpoints ?? []).map(v => ({ ...v }))
  } catch (err) {
    if (!signal.aborted) errorMsg.value = err instanceof PlatformError ? err.message : t('读取已发布纯空间场景失败', 'Failed to load published spatial scene')
  } finally {
    if (!signal.aborted) loading.value = false
  }
}

watch([sessionKey, activeSetupVersion], ([session], _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  if (session) void loadActiveSpatialScene(controller.signal)
}, { immediate: true })
</script>

<template>
  <section class="spatial-cockpit" data-testid="p17-spatial-cockpit" :data-setup-version="activeSetupVersion" :data-scene-version="scene ? `${scene.sceneId}@${scene.version}` : ''">
    <div class="spatial-cockpit-bar">
      <div class="bar-left">
        <strong>{{ project.activeProject?.name || project.currentProjectId }}</strong>
        <ElTag size="small" type="success" effect="plain" data-testid="p17-spatial-setup-rev">
          {{ t('生效修订', 'Active revision') }} · {{ activeSetupVersion }}
        </ElTag>
        <ElTag v-if="scene" size="small" type="info" effect="plain" data-testid="p17-spatial-scene-tag">
          {{ scene.sceneId }} · v{{ scene.version }}
        </ElTag>
      </div>
      <div class="bar-right">
        <ElButton v-for="vp in viewpoints" :key="vp.id" size="small" plain @click="viewportRef?.flyToViewpoint(vp)">
          {{ vp.name }}
        </ElButton>
        <ElButton size="small" plain @click="viewportRef?.flyToExtent()">{{ t('复位全图', 'Reset extent') }}</ElButton>
      </div>
    </div>

    <ElAlert v-if="errorMsg" type="error" :title="errorMsg" :closable="false" show-icon style="margin-bottom: 8px;" />
    <ElAlert v-else-if="!loading && !scene" type="info" :closable="false" show-icon style="margin-bottom: 8px;"
      :title="t('当前工程尚未发布纯空间场景，请由工程与数据管理员在 P16 场景装配发布。', 'No published spatial scene yet. Publish one in P16 Scene Studio.')" />

    <div class="spatial-cockpit-stage">
      <SpatialLayerViewport ref="viewportRef" :layers="layers" :extent-bounds="extentBounds" :initial-viewpoint="viewpoints[0]" />

      <FloatingGlassWing :title="t('空间图层控制', 'Spatial layers')">
        <ul class="cockpit-layer-list" data-testid="p17-spatial-layer-list">
          <li v-for="layer in layers" :key="layer.layerId" class="cockpit-layer-item">
            <div class="item-head">
              <ElCheckbox v-model="layer.visible">{{ layer.name }}</ElCheckbox>
              <ElTag size="small" effect="plain">{{ layer.kind }}</ElTag>
            </div>
            <div v-if="layer.kind === 'imagery'" class="item-opacity">
              <span>{{ t('透明度', 'Opacity') }}</span>
              <ElSlider :model-value="Math.round((layer.opacity ?? 1) * 100)" :min="10" :max="100" size="small"
                @update:model-value="(v: number | number[]) => { layer.opacity = (Array.isArray(v) ? v[0] : v) / 100 }" />
            </div>
          </li>
        </ul>
      </FloatingGlassWing>

      <FloatingGlassWing side="right" :title="t('图层来源与高程基准', 'Provenance & datum')">
        <dl class="provenance-dl" data-testid="p17-spatial-provenance">
          <dt>{{ t('生效配置修订', 'Setup revision') }}</dt><dd><code>{{ activeSetupVersion }}</code></dd>
          <dt>{{ t('空间范围', 'WGS84 bounds') }}</dt><dd><code>{{ extentBounds ? extentBounds.map(n => n.toFixed(4)).join(', ') : '—' }}</code></dd>
          <template v-for="layer in layers" :key="layer.layerId + '-meta'">
            <dt>{{ layer.name }}</dt>
            <dd>
              <code>{{ layer.asset.assetId }} @ {{ layer.asset.version }}</code>
              <template v-if="layer.verticalDatum"> · {{ layer.verticalDatum }}</template>
              <template v-if="layer.geoidOffsetM != null"> ({{ layer.geoidOffsetM >= 0 ? '+' : '' }}{{ layer.geoidOffsetM }} m)</template>
            </dd>
          </template>
        </dl>
      </FloatingGlassWing>
    </div>
  </section>
</template>

<style scoped>
.spatial-cockpit { display: flex; flex-direction: column; height: 100%; min-height: 400px; gap: 8px; }
.spatial-cockpit-bar { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 8px; padding: 6px 10px; border: 1px solid var(--line); border-radius: 6px; background: var(--panel); }
.bar-left, .bar-right { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.spatial-cockpit-stage { position: relative; flex: 1; min-height: 360px; border: 1px solid var(--line); border-radius: 8px; overflow: hidden; }
.cockpit-layer-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 8px; font-size: 12px; }
.cockpit-layer-item { padding: 6px 8px; border: 1px solid var(--line); border-radius: 6px; background: var(--panel-raised); display: grid; gap: 4px; }
.item-head { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
.item-opacity { display: flex; align-items: center; gap: 8px; }
.item-opacity :deep(.el-slider) { flex: 1; }
.provenance-dl { display: grid; gap: 4px; margin: 0; font-size: 12px; }
.provenance-dl dt { color: var(--muted); }
.provenance-dl dd { margin: 0 0 6px; overflow-wrap: anywhere; }
</style>
