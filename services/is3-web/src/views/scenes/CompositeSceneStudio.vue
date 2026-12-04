<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import SceneLayerProvenance from './SceneLayerProvenance.vue'
import { hasReadyResult } from './floodScene'
import { useWorkbench } from '../../workbench/context'
import { useAnalysisWorkflow, type Manifest, type Sample } from '../tasks/analysisWorkflow'
import OfficialFbxViewport, { type ViewportCameraState } from './OfficialFbxViewport.vue'
import { evaluateColorRules } from './modelNormalization'
import type { SceneProfile } from './sceneProfiles'

const props = defineProps<{ profile: SceneProfile }>()
const { t } = useWorkbench()
const { api, signal, busy, error, perform, manifest, sample } = useAnalysisWorkflow()

const viewport = ref<InstanceType<typeof OfficialFbxViewport>>()
const savedView = ref<ViewportCameraState>()
const layersCollapsed = ref(window.matchMedia('(max-width: 560px)').matches)
const resultsCollapsed = ref(window.matchMedia('(max-width: 720px)').matches)
const selected = ref('')
const resultManifest = ref<Manifest>()
const samples = ref<Record<string, Sample>>({})
const showBeacons = ref(true)
const applyRuleColors = ref(true)
const showGisBasemap = ref(true)
const showGisFootprints = ref(true)
const layerVisibility = reactive<Record<string, boolean>>({})

const objectList = computed(() => props.profile.resultBinding?.objects ?? [])
const objectIds = computed(() => objectList.value.map(item => String(item.id)))

watch(() => props.profile, next => {
  for (const key of Object.keys(layerVisibility)) delete layerVisibility[key]
  for (const layer of next.modelLayers) layerVisibility[layer.id] = true
  selected.value = next.resultBinding?.objects[0]?.id ?? ''
  savedView.value = undefined
  resultManifest.value = undefined
  samples.value = {}
  if (next.resultBinding) void loadResults()
}, { immediate: true })

async function loadResults() {
  const binding = props.profile.resultBinding
  if (!binding) return
  await perform(async () => {
    if (!await hasReadyResult(api, binding.resultId, signal)) return
    const current = await manifest(binding.resultId)
    resultManifest.value = current
    const simulationTime = current.files[0]?.simulationTime
    if (!simulationTime) return
    const records = await Promise.all(
      binding.objects.map(obj => sample(current.resultId, {
        objectId: String(obj.id),
        simulationTime,
        gridVersion: current.gridVersion,
      })),
    )
    samples.value = Object.fromEntries(records.map(row => [String(row.objectId), row]))
  })
}

const activeColors = computed<Record<string, string | undefined>>(() => {
  if (!applyRuleColors.value) return {}
  return Object.fromEntries(objectIds.value.map(id => {
    const value = samples.value[id]?.displayValue
    return [id, evaluateColorRules(value, props.profile.colorRules)?.color]
  }))
})

interface StudioLayerNode {
  id: string
  label: string
  kind: 'group' | 'model-layer' | 'beacons' | 'rules' | 'gis-basemap' | 'gis-footprints'
  layerId?: string
  reference?: string
  children?: StudioLayerNode[]
}

const layerTree = computed<StudioLayerNode[]>(() => {
  const gisChildren: StudioLayerNode[] = [
    { id: 'gis-ortho', label: t('GIS 正射底图', 'GIS orthophoto'), kind: 'gis-basemap' },
    { id: 'gis-footprints', label: t('周边工程矢量轮廓', 'Surrounding vector footprints'), kind: 'gis-footprints' },
  ]
  const modelChildren: StudioLayerNode[] = props.profile.modelLayers.map(layer => ({
    id: `model-${layer.id}`,
    label: t(layer.labelZh, layer.labelEn),
    reference: layer.assetId + ' · v' + layer.version,
    kind: 'model-layer',
    layerId: layer.id,
  }))
  const overlayChildren: StudioLayerNode[] = [
    { id: 'overlay-beacons', label: t('三维标注与标柱', '3D labels & beacons'), kind: 'beacons' },
  ]
  if (props.profile.colorRules.length) {
    overlayChildren.push({
      id: 'overlay-rules',
      label: t('成果阈值着色规则', 'Result threshold coloring'),
      kind: 'rules',
    })
  }
  return [
    { id: 'group-gis', label: t('地理底图', 'Geographic basemap'), kind: 'group', children: gisChildren },
    { id: 'group-models', label: t('场景模型图层', 'Scene model layers'), kind: 'group', children: modelChildren },
    { id: 'group-overlays', label: t('叠加与渲染规则', 'Overlays & render rules'), kind: 'group', children: overlayChildren },
  ]
})

const tableRows = computed(() => {
  const binding = props.profile.resultBinding
  if (!binding) return []
  return binding.objects.map(obj => {
    const id = String(obj.id)
    const row = samples.value[id]
    const value = row?.displayValue
    const rule = evaluateColorRules(value, props.profile.colorRules)
    return {
      id,
      name: t(obj.zh, obj.en),
      value,
      formatted: value == null ? '—' : `${value.toFixed(binding.decimals)} ${binding.unit}`,
      rule,
    }
  })
})

function pickObject(id: string) {
  selected.value = String(id)
  viewport.value?.focusObject(String(id))
}

function rememberCurrentView() {
  const state = viewport.value?.rememberView()
  if (state) savedView.value = state
}

function restoreRememberedView() {
  if (savedView.value) viewport.value?.restoreView(savedView.value)
}

</script>

<template>
  <div class="composite-studio" data-testid="p16-composite-studio">
    <p v-if="error" role="alert" class="composite-alert">{{ error }}</p>
    <div class="studio-columns viewport-layout">

      <div class="is3-panel stage">
        <div class="stage-bar">
          <ElButton size="small" @click="rememberCurrentView">{{ t('记住视点', 'Remember viewpoint') }}</ElButton>
          <ElButton v-if="savedView" size="small" @click="restoreRememberedView">{{ t('恢复记录视点', 'Restore saved view') }}</ElButton>
          <ElButton v-if="profile.resultBinding" size="small" type="primary" :loading="busy" data-testid="p16-reload-results" @click="loadResults">
            {{ t('读取成果核值', 'Load result checks') }}
          </ElButton>
        </div>
        <div class="viewport-host">
          <OfficialFbxViewport
            ref="viewport"
            immersive
            enable-gis-basemap
            viewport-id="p16-viewport"
            :layers="profile.modelLayers"
            :layer-visibility="layerVisibility"
            :show-beacons="showBeacons"
            :show-gis-basemap="showGisBasemap"
            :show-gis-footprints="showGisFootprints"
            :gis-placement="profile.gisPlacement"
            :allowed-ids="objectIds"
            :colors="activeColors"
            :selected="selected"
            :view-angle="0"
            :camera-direction="profile.cameraDirection"
            :pick-labels="objectIds"
            @pick="pickObject"
          />
      <FloatingGlassWing v-model:collapsed="layersCollapsed" class="layers" :title="t('场景图层', 'Scene layers')">
        <SceneLayerProvenance :profile="profile" :manifest="resultManifest" />
        <ElTree :data="layerTree" node-key="id" :indent="12" default-expand-all :expand-on-click-node="false"
          :aria-label="t('场景图层', 'Scene layers')" data-testid="p16-layer-tree">
          <template #default="{ data }: { data: StudioLayerNode }">
            <ElCheckbox v-if="data.kind === 'gis-basemap'" v-model="showGisBasemap"
              data-testid="p16-layer-gis" @click.stop>{{ data.label }}</ElCheckbox>
            <ElCheckbox v-else-if="data.kind === 'gis-footprints'" v-model="showGisFootprints" :disabled="!showGisBasemap"
              data-testid="p16-layer-footprints" @click.stop>{{ data.label }}</ElCheckbox>
            <ElCheckbox v-else-if="data.kind === 'model-layer' && data.layerId" v-model="layerVisibility[data.layerId]"
              :data-testid="`p16-layer-${data.layerId}`" @click.stop><span data-is3-source-label>{{ data.label }}</span><small>{{ data.reference }}</small></ElCheckbox>
            <ElCheckbox v-else-if="data.kind === 'beacons'" v-model="showBeacons"
              data-testid="p16-layer-beacons" @click.stop>{{ data.label }}</ElCheckbox>
            <ElCheckbox v-else-if="data.kind === 'rules'" v-model="applyRuleColors"
              data-testid="p16-layer-rules" @click.stop>{{ data.label }}</ElCheckbox>
            <span v-else class="suite-muted">{{ data.label }}</span>
          </template>
        </ElTree>
        <div v-if="profile.colorRules.length" class="rule-legend">
          <small class="hint">{{ t('规则色标', 'Color rules') }}</small>
          <div class="legend-items">
            <span v-for="rule in profile.colorRules" :key="rule.color + rule.threshold" class="legend-item">
              <i :style="{ background: rule.color }"></i>{{ t(rule.labelZh, rule.labelEn) }}
            </span>
          </div>
        </div>
      </FloatingGlassWing>

        <FloatingGlassWing v-model:collapsed="resultsCollapsed" class="review" side="right" :title="t('成果核值', 'Result checks')">
        <p class="hint" v-if="resultManifest">
          {{ resultManifest.resultId }} · {{ resultManifest.modelVersion }} · {{ resultManifest.verticalDatum }}
        </p>
        <p v-if="busy && !resultManifest" class="hint" role="status">{{ t('正在读取成果…', 'Loading results…') }}</p>
        <table v-else-if="tableRows.length" class="result-checks" data-testid="p16-result-table">
          <thead><tr>
            <th scope="col">{{ t('对象', 'Object') }}</th>
            <th scope="col">{{ t(profile.resultBinding?.metricLabelZh ?? '指标', profile.resultBinding?.metricLabelEn ?? 'Metric') }}</th>
            <th scope="col">{{ t('状态', 'Status') }}</th>
          </tr></thead>
          <tbody>
            <tr v-for="row in tableRows" :key="row.id" :data-selected="row.id === selected" @click="pickObject(row.id)">
              <th scope="row"><button type="button" :title="row.name" :aria-pressed="row.id === selected"
                @click.stop="pickObject(row.id)">{{ row.id }}</button></th>
              <td class="reading">{{ row.formatted }}</td>
              <td>
                <span v-if="row.rule" class="result-grade">
                  <i :style="{ backgroundColor: row.rule.color }" aria-hidden="true"></i>{{ t(row.rule.labelZh, row.rule.labelEn) }}
                </span>
                <span v-else>—</span>
              </td>
            </tr>
          </tbody>
        </table>
        <p v-else class="hint">{{ t('暂无可核对的成果。', 'No results to check.') }}</p>
        </FloatingGlassWing>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.composite-studio { height: 100%; min-height: 390px; display: flex; flex-direction: column; }
.composite-alert { color: var(--danger); border: 1px solid var(--line); border-radius: 6px; padding: 8px 10px; margin: 0 0 8px; }
.studio-columns { display: flex; flex: 1; min-width: 0; min-height: 380px; }
.stage { position: relative; isolation: isolate; display: flex; flex-direction: column; flex: 1; min-width: 0; overflow: hidden; }
.stage-bar { display: flex; flex-wrap: wrap; flex: none; justify-content: flex-end; min-height: 34px; align-items: center;
  gap: 6px; padding: 4px 8px; border-bottom: 1px solid var(--line); }
.stage-bar .el-button { margin: 0; }
.viewport-host { position: relative; flex: 1; display: flex; flex-direction: column; min-width: 0; min-height: 340px; }
.layers { width: min(248px, 34%); }
.layers, .review { max-height: calc(100% - 75px); }
.layers :deep(.el-tree) { background: transparent; --el-tree-node-content-height: auto; }
.layers :deep(.el-tree-node__content) { min-height: 26px; padding-inline-end: 4px; align-items: flex-start; }
.layers :deep(.el-tree-node__content > .suite-muted) { padding-block: 3px; min-width: 0; white-space: normal; overflow-wrap: anywhere; }
.layers :deep(.el-checkbox) { height: auto; min-height: 26px; min-width: 0; margin: 0; }
.layers :deep(.el-checkbox__label) { white-space: normal; min-width: 0; overflow-wrap: anywhere; color: var(--text); line-height: 1.4; }
.layers :deep(.el-checkbox__label small) { display: block; color: var(--muted); font-size: var(--type-meta); }
.layers :deep(.el-tree-node__expand-icon) { align-self: flex-start; }
.hint { color: var(--muted); font-size: var(--type-meta); margin: 1px 0 6px; overflow-wrap: anywhere; }
.rule-legend { margin-block-start: 6px; padding-block-start: 5px; border-top: 1px solid var(--line); }
.legend-items { display: grid; gap: 4px; font-size: var(--type-meta); }
.legend-item { display: inline-flex; align-items: baseline; gap: 6px; overflow-wrap: anywhere; }
.legend-item i { width: 8px; height: 8px; border-radius: 2px; flex: none; }
.result-checks { table-layout: fixed; width: 100%; border-collapse: collapse; font-size: var(--type-body); }
.result-checks th, .result-checks td { border-bottom: 1px solid var(--line); padding: 5px 4px; text-align: start; overflow-wrap: anywhere; }
.result-checks thead { background: var(--panel-raised); color: var(--muted); font-size: var(--type-meta); }
.result-checks th:first-child { width: 27%; }
.result-checks th:last-child { width: 36%; }
.result-checks tbody tr { cursor: pointer; }
.result-checks tbody tr:hover { background: var(--panel-raised); }
.result-checks tbody tr[data-selected='true'] { background: var(--accent-soft); }
.result-checks button { border: 0; background: none; color: var(--accent); padding: 4px 0; max-width: 100%; font: inherit;
  text-align: start; cursor: pointer; overflow-wrap: anywhere; }
.result-grade { display: flex; align-items: baseline; gap: 4px; font-size: var(--type-meta); }
.result-grade i { display: inline-block; width: 7px; height: 7px; border-radius: 2px; flex: none; }
.reading { font-variant-numeric: tabular-nums; font-weight: 600; }
@media (max-width: 720px) {
  .composite-studio { height: auto; }
  .viewport-host { min-height: max(342px, 62dvh); }
  .layers:not(.collapsed) { width: min(232px, 65%); }
  .review { position: relative; margin: 5px 6px; inset: auto; width: auto; max-width: none; max-height: none; }
  .review.collapsed { width: auto; max-width: none; }
}
</style>
