<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import SpatialLayerViewport, { type SpatialLayerSpec } from '../scenes/SpatialLayerViewport.vue'

type Anchor = components['schemas']['SpatialAnchor']
type Pose = components['schemas']['R2SpatialModelRegistration']
type ModelAsset = { assetId: string; version: string; fileName?: string | null; mediaType?: string }
type Coordinate = 'longitude' | 'latitude' | 'heightM' | 'headingDeg' | 'pitchDeg' | 'rollDeg' | 'scale'
const props = defineProps<{ files: ModelAsset[]; initial?: ModelAsset; editable: boolean }>()
const emit = defineEmits<{ close: [] }>()
const { api, project, t } = useWorkbench()
const keyOf = (asset: ModelAsset) => JSON.stringify([String(asset.assetId), String(asset.version)])
const selection = ref('')
const selected = computed(() => props.files.find(file => keyOf(file) === selection.value))
const revision = ref<Pose>()
const draft = ref<Partial<Anchor>>({})
const loading = ref(false)
const saving = ref(false)
const ready = ref(false)
const report = ref('')
const surface = ref<InstanceType<typeof SpatialLayerViewport>>()
const modelLayer = ref<{ kind: 'model' | 'tileset3d'; entryFileKey?: string }>()

const coordinates: { key: Coordinate; zh: string; en: string; min: number; max: number; step: number }[] = [
  { key: 'longitude', zh: '经度（°）', en: 'Longitude (°)', min: -180, max: 180, step: .000001 },
  { key: 'latitude', zh: '纬度（°）', en: 'Latitude (°)', min: -90, max: 90, step: .000001 },
  { key: 'heightM', zh: '高程（m）', en: 'Elevation (m)', min: -20000, max: 100000, step: .1 },
  { key: 'headingDeg', zh: '航向（°）', en: 'Heading (°)', min: -360, max: 360, step: .1 },
  { key: 'pitchDeg', zh: '俯仰（°）', en: 'Pitch (°)', min: -90, max: 90, step: .1 },
  { key: 'rollDeg', zh: '横滚（°）', en: 'Roll (°)', min: -180, max: 180, step: .1 },
  { key: 'scale', zh: '比例', en: 'Scale', min: .000001, max: 10000, step: .01 },
]
const defaults = computed<Partial<Anchor>>(() => {
  const spatial = project.activeProject?.spatial
  return {
    longitude: spatial?.originLon, latitude: spatial?.originLat,
    heightM: spatial?.originAlt ?? 0, verticalDatum: spatial?.verticalDatum || 'WGS84',
    headingDeg: 0, pitchDeg: 0, rollDeg: 0, scale: 1,
  }
})
const terrain = computed(() => project.setup?.geography?.region?.terrain)
const invalid = computed(() => coordinates.some(field => {
  const value = draft.value[field.key]
  return typeof value !== 'number' || !Number.isFinite(value) || value < field.min || value > field.max
}))
const initialDraft = () => ({ ...defaults.value, ...revision.value?.anchor })
const changed = computed(() => !revision.value || coordinates.some(field => draft.value[field.key] !== initialDraft()[field.key])
  || draft.value.verticalDatum !== initialDraft().verticalDatum
  || draft.value.geoidOffsetM !== initialDraft().geoidOffsetM)
const layers = computed<SpatialLayerSpec[]>(() => {
  if (!selected.value || !modelLayer.value || loading.value) return []
  const anchor = invalid.value ? initialDraft() : draft.value
  if (anchor.longitude == null || anchor.latitude == null || anchor.heightM == null) return []
  const result: SpatialLayerSpec[] = terrain.value ? [{
    layerId: 'project-terrain', kind: 'terrain', name: t('工程地形', 'Project terrain'),
    asset: terrain.value.asset, visible: true, verticalDatum: terrain.value.verticalDatum,
  }] : []
  return [...result, {
    layerId: 'registered-model', ...modelLayer.value, name: selected.value.fileName || selected.value.assetId,
    asset: { assetId: selected.value.assetId, version: selected.value.version }, visible: true, anchor: anchor as Anchor,
  }]
})

watch(() => props.files, files => {
  if (files.some(file => keyOf(file) === selection.value)) return
  const initial = props.initial && files.find(file => keyOf(file) === keyOf(props.initial!))
  const selectedFile = initial || files[0]
  selection.value = selectedFile ? keyOf(selectedFile) : ''
}, { immediate: true })

watch(selected, async (asset, _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  report.value = ''
  ready.value = false
  revision.value = undefined
  modelLayer.value = undefined
  draft.value = initialDraft()
  if (!asset) return
  loading.value = true
  try {
    const request = api.json<Pose>('/assets/{assetId}/versions/{version}/spatial-registration', {
      params: { assetId: asset.assetId, version: asset.version }, signal: controller.signal,
    }).catch(error => {
      if (error instanceof PlatformError && error.status === 404) return undefined
      throw error
    })
    const manifest = asset.mediaType === 'application/vnd.is3.spatial-bundle+json'
      ? api.readFile(asset, controller.signal).then(response => response.json() as Promise<{ kind: string; entryFileKey?: string }>)
      : Promise.resolve(undefined)
    const [saved, bundle] = await Promise.all([request, manifest])
    if (controller.signal.aborted) return
    if (bundle && (bundle.kind !== 'gltf_bundle' && bundle.kind !== 'tileset_3d' || !bundle.entryFileKey))
      throw new Error(t('资料包缺少可用的三维入口。', 'The bundle has no usable 3D entry.'))
    modelLayer.value = { kind: bundle?.kind === 'tileset_3d' ? 'tileset3d' : 'model', entryFileKey: bundle?.entryFileKey }
    revision.value = saved
    draft.value = initialDraft()
  } catch (error) {
    if (!controller.signal.aborted) report.value = error instanceof Error ? error.message : t('无法读取模型版本。', 'Model version unavailable.')
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

function move(longitude: number, latitude: number) {
  draft.value = { ...draft.value, longitude, latitude }
}

function ground() {
  if (draft.value.longitude == null || draft.value.latitude == null) return
  const height = surface.value?.groundHeight(draft.value.longitude, draft.value.latitude)
  if (height == null) {
    report.value = t('等待地形载入后再贴地。', 'Wait for terrain to load before clamping.')
    return
  }
  draft.value = { ...draft.value, heightM: Number(height.toFixed(3)), verticalDatum: 'WGS84', geoidOffsetM: 0 }
  report.value = ''
}

async function save() {
  if (!selected.value || !props.editable || invalid.value || !ready.value || saving.value) return
  saving.value = true
  report.value = ''
  try {
    revision.value = await api.json<Pose>('/assets/{assetId}/versions/{version}/spatial-registration', {
      method: 'PUT', params: { assetId: selected.value.assetId, version: selected.value.version },
      body: { expectedRevision: revision.value?.revision ?? 0, anchor: draft.value },
    })
    draft.value = initialDraft()
    ElMessage.success(t('配准及变换矩阵已保存', 'Registration and transform saved'))
  } catch (error) {
    report.value = error instanceof Error ? error.message : t('配准未保存。', 'The registration could not be saved.')
  } finally { saving.value = false }
}
</script>

<template>
  <ElDialog :model-value="true" :title="t('模型配准', 'Model registration')" width="min(1180px, 96vw)" append-to-body
    :close-on-click-modal="false" @close="emit('close')">
    <div class="registration-layout" data-testid="p02-spatial-registration">
      <SpatialLayerViewport ref="surface" :layers="layers" :editable-layer-id="editable && !saving ? 'registered-model' : undefined"
        @loaded="count => ready = count > 0 && count === layers.length"
        @status="state => { if (state !== 'ready') ready = false }"
        @anchor-move="move" />
      <section>
        <ElForm label-position="top" novalidate @submit.prevent="save">
          <ElFormItem :label="t('已入库模型', 'Registered model')">
            <ElSelect v-model="selection" filterable :disabled="saving" data-testid="p02-registration-asset">
              <ElOption v-for="file in files" :key="keyOf(file)" :value="keyOf(file)"
                :label="(file.fileName || file.assetId) + ' · v' + file.version" />
            </ElSelect>
          </ElFormItem>
          <p v-if="!files.length" class="case-caption">{{ t('请先上传 glTF、GLB 或三维模型资料包。', 'Upload a glTF, GLB, or 3D model bundle first.') }}</p>
          <div v-else class="registration-coordinates">
            <ElFormItem v-for="field in coordinates" :key="field.key" :label="t(field.zh, field.en)">
              <ElInputNumber v-model="draft[field.key]" :min="field.min" :max="field.max" :step="field.step" :controls="false"
                :disabled="!editable || loading || saving" :data-testid="'p02-registration-' + field.key" />
            </ElFormItem>
          </div>
          <p v-if="selected" class="case-caption">{{ t('高程基准', 'Vertical datum') }} · {{ draft.verticalDatum || 'WGS84' }}</p>
          <p v-if="editable && selected && ready" class="case-caption">{{ t('在三维视口拖动模型可调整经纬度。', 'Drag the model in the 3D view to adjust its location.') }}</p>
          <ElAlert v-if="report" :title="report" type="error" :closable="false" />
          <ElTag v-if="revision" type="success" effect="plain" data-testid="p02-registration-revision">
            {{ t('已保存配准', 'Saved registration') }} · {{ revision.revision }}
          </ElTag>
          <div class="case-row registration-actions">
            <ElButton :disabled="!editable || !ready || loading || saving" @click="ground">{{ t('贴地', 'Clamp to ground') }}</ElButton>
            <ElButton :disabled="!editable || loading || saving" @click="draft = initialDraft(); report = ''">{{ t('还原', 'Revert') }}</ElButton>
            <ElButton type="primary" native-type="submit" :disabled="!editable || !ready || invalid || !changed"
              :loading="saving" data-testid="p02-registration-save">{{ t('保存配准', 'Save registration') }}</ElButton>
          </div>
        </ElForm>
      </section>
    </div>
  </ElDialog>
</template>

<style scoped>
.registration-layout { display: grid; grid-template-columns: minmax(0, 1.7fr) minmax(260px, 1fr); gap: 14px; }
.registration-coordinates { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 0 10px; }
.registration-coordinates :deep(.el-input-number) { width: 100%; }
.registration-actions { margin-top: 12px; flex-wrap: wrap; }
.registration-layout :deep(.spatial-viewport) { min-height: 370px; border-radius: 6px; }
@media (max-width: 760px) { .registration-layout { grid-template-columns: 1fr; } }
</style>
