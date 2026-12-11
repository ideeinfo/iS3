<script setup lang="ts">
import { computed, onUnmounted, ref, watch } from 'vue'
import { useWorkbench } from '../../workbench/context'
import { assetCatalog, type FileMeta } from '../projects/projectCatalog'
import type { components } from '../../generated/platform.openapi'
import { sceneGeography } from './geographicScene'
import type { SceneProfile } from './sceneProfiles'

type Schema = components['schemas']
const props = defineProps<{
  popover?: boolean
  profile: SceneProfile
  scene?: Schema['Scene']
  manifest?: Schema['Manifest']
  terrain?: Schema['AssetRef']
  activeTime?: string
  extrapolated?: boolean
}>()
const { api, auth, project, t } = useWorkbench()
const files = ref<FileMeta[]>([])
const catalogError = ref(false)
const opened = ref(false)
let pending: AbortController | undefined
const configured = computed(() => {
  const items = new Map<string, Schema['AssetRef']>()
  const add = (r?: Schema['AssetRef']) => { if (r) items.set(JSON.stringify([String(r.assetId),String(r.version)]), r) }
  add(props.scene?.model)
  add(props.terrain)
  const geography = sceneGeography(project.setup)
  add(geography?.scene)
  add(geography?.image)
  add(geography?.globe)
  geography?.sources?.forEach(add)
  geography?.region?.imagery.forEach(layer => add(layer.asset))
  add(geography?.region?.terrain?.asset)
  props.scene?.layerBindings.forEach(layer => add(layer.asset))
  props.profile.modelLayers.forEach(layer => add({ assetId: layer.assetId, version: layer.version }))
  return [...items.values()]
})
const sources = computed(() => files.value.filter(file =>
  configured.value.some(ref => file.assetId === ref.assetId && file.version === ref.version)))
watch([opened, () => api.sessionContext()], async ([active]) => {
  pending?.abort()
  files.value = []
  catalogError.value = false
  if (!active || auth.session?.role !== 'project_admin') return
  const request = new AbortController()
  pending = request
  try {
    const rows = await assetCatalog(api, request.signal)
    if (!request.signal.aborted) files.value = rows
  } catch {
    if (!request.signal.aborted) catalogError.value = true
  }
})
onUnmounted(() => pending?.abort())
function toggle(e: Event) { opened.value = (e.currentTarget as HTMLDetailsElement).open }
</script>

<template>
  <details class="layer-provenance" :class="{ popover }" data-testid="layer-provenance" @toggle="toggle">
    <summary>{{ t('图层来源', 'Layer provenance') }}</summary>
    <div class="source-readout">
      <dl>
        <dt>{{ t('工程高程基准', 'Engineering vertical datum') }}</dt>
        <dd>{{ manifest?.verticalDatum ?? project.activeProject?.spatial.verticalDatum ?? '—' }}</dd>
        <template v-if="configured.length">
          <dt>{{ t('配置的模型和地形', 'Configured models and terrain') }}</dt>
          <dd><ul><li v-for="ref in configured" :key="JSON.stringify(ref)">{{ ref.assetId }} · v{{ ref.version }}</li></ul></dd>
        </template>
        <template v-if="manifest">
          <dt>{{ t('成果 / 网格 / 单位', 'Result / grid / unit') }}</dt>
          <dd>{{ manifest.resultId }} · {{ manifest.gridVersion }} · {{ manifest.unit }}</dd>
          <dt>{{ t('原始时次与文件摘要', 'Source frames and file digests') }}</dt>
          <dd><ul><li v-for="frame in manifest.files" :key="JSON.stringify([frame.simulationTime,frame.file.assetId])">
            <time>{{ frame.simulationTime }}</time> · {{ frame.file.assetId }} v{{ frame.file.version }}
            <code>SHA-256 {{ frame.file.sha256 }}</code>
          </li></ul></dd>
        </template>
        <template v-if="activeTime">
          <dt>{{ t('当前时次', 'Displayed time') }}</dt>
          <dd>{{ activeTime }} · {{ extrapolated ? t('外推模拟', 'Extrapolated simulation') : t('原始成果', 'Source result') }}</dd>
        </template>
        <template v-if="sources.length"><dt>{{ t('已登记原件 SHA-256', 'Registered source SHA-256') }}</dt>
          <dd><ul><li v-for="file in sources" :key="JSON.stringify([file.assetId,file.version])">{{ file.assetId }} v{{ file.version }} <code>{{ file.sha256 }}</code></li></ul></dd>
        </template>
      </dl>
      <p v-if="catalogError" role="status">{{ t('原件目录读取失败，可收起后重试。', 'Could not load source files. Close and reopen to retry.') }}</p>
    </div>
  </details>
</template>

<style scoped>
.layer-provenance { padding: 4px 8px; color: var(--text-primary, inherit); }
.popover { position: relative; margin-inline-start: auto; }
.popover > .source-readout {
  position: absolute; z-index: 6; inset-block-start: 100%; inset-inline-end: 0; width: min(440px, 80vw);
  max-height: 52dvh; overflow: auto; box-sizing: border-box; padding: 4px 12px;
  border: 1px solid var(--line); border-radius: 6px; background: var(--panel); color: var(--text);
  box-shadow: 0 4px 16px rgb(0 0 0 / 12%);
}
summary { cursor: pointer; font-weight: 600; width: fit-content; }
dl { margin: 8px 0; display: grid; grid-template-columns: minmax(78px, auto) 1fr; gap: 6px 12px; font-size: 13px; }
dd, ul { margin: 0; padding: 0; list-style: none; min-width: 0; overflow-wrap: anywhere; }
code { display: block; font-size: 12px; }
</style>
