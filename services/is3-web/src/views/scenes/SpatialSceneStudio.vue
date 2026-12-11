<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  ElAlert, ElButton, ElCheckbox, ElForm, ElFormItem, ElInput, ElInputNumber,
  ElMessage, ElOption, ElSelect, ElSlider, ElTag,
} from 'element-plus'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { assetCatalog, type FileMeta, type ListedObject } from '../projects/projectCatalog'
import SpatialLayerViewport, { type SceneViewpoint, type SpatialLayerSpec } from './SpatialLayerViewport.vue'
import { activeSpatialScene, type SpatialSceneRef } from './spatialSceneSelection'

type Scene = components['schemas']['Scene']
type SceneVersionEntry = components['schemas']['SceneVersionEntry']

const { api, auth, project, sessionKey, t } = useWorkbench()
const viewportRef = ref<InstanceType<typeof SpatialLayerViewport>>()

const canEdit = computed(() => auth.session?.role === 'project_admin')
const objects = ref<ListedObject[]>([])
const rootObjectId = computed(() => {
  const doc = project.setupDocument as Record<string, unknown> | undefined
  const reg = doc?.registry as Record<string, unknown> | undefined
  const root = reg?.rootObjectId ?? 'AREA-' + project.currentProjectId
  return objects.value.find(object => String(object.objectId) === String(root))?.objectId
    ?? objects.value.find(object => !object.parentId && object.kind === 'area')?.objectId
    ?? objects.value.find(object => !object.parentId)?.objectId ?? ''
})
const extentBounds = computed<[number, number, number, number] | undefined>(() => {
  const doc = project.setupDocument as Record<string, unknown> | undefined
  const geo = doc?.geography as Record<string, unknown> | undefined
  const ext = geo?.extent as Record<string, unknown> | undefined
  const b = ext?.bounds
  return Array.isArray(b) && b.length === 4 && b.every(v => typeof v === 'number') ? b as [number, number, number, number] : undefined
})

const sceneId = ref('SC-SPATIAL')
const sceneVersion = ref('1')
const versions = ref<SceneVersionEntry[]>([])
const assets = ref<FileMeta[]>([])
const layers = ref<SpatialLayerSpec[]>([])
const viewpoints = ref<SceneViewpoint[]>([])
const loadedLayers = ref(0)
const selectedAssetKey = ref('')
const addKind = ref<SpatialLayerSpec['kind']>('imagery')
const addName = ref('')
const busy = ref(false)
const saving = ref(false)
const publishing = ref(false)
const statusState = ref<'draft' | 'published' | 'unsaved'>('unsaved')
const alertMsg = ref('')

// Viewpoint editor
const vpName = ref('')
const projectLocation = computed(() => {
  const bounds = extentBounds.value
  const spatial = project.activeProject?.spatial
  return { longitude: bounds ? (bounds[0] + bounds[2]) / 2 : spatial?.originLon,
    latitude: bounds ? (bounds[1] + bounds[3]) / 2 : spatial?.originLat, heightM: spatial?.originAlt ?? 0 }
})
const vpLon = ref<number>()
const vpLat = ref<number>()
const vpHeight = ref(650)

async function loadWorkspace(signal: AbortSignal) {
  busy.value = true
  alertMsg.value = ''
  try {
    const [catalog, sceneList, projectObjects] = await Promise.all([
      canEdit.value ? assetCatalog(api, signal) : Promise.resolve([]),
      api.json<SceneVersionEntry[]>('/scenes', { signal }),
      api.json<ListedObject[]>('/objects', { signal }),
    ])
    if (signal.aborted) return
    assets.value = catalog
    versions.value = sceneList
    objects.value = projectObjects
    const spatialRef = (project.setupDocument as Record<string, unknown> | undefined)?.spatialScene as SpatialSceneRef | undefined
    const targetEntry = activeSpatialScene(sceneList, spatialRef)
      ?? sceneList.find(s => s.sceneMode === 'spatial-layers' && s.state === 'draft')
    if (targetEntry) {
      sceneId.value = targetEntry.sceneId
      sceneVersion.value = targetEntry.version
      statusState.value = targetEntry.state === 'published' ? 'published' : 'draft'
      const loaded = await api.json<Scene>('/scenes/{sceneId}/versions/{version}', {
        params: { sceneId: targetEntry.sceneId, version: targetEntry.version }, signal,
      })
      if (signal.aborted) return
      layers.value = loaded.spatialLayers ? loaded.spatialLayers.map(l => ({ ...l })) : []
      viewpoints.value = loaded.viewpoints ? loaded.viewpoints.map(v => ({ ...v })) : []
    }
  } catch (err) {
    if (!signal.aborted) alertMsg.value = err instanceof PlatformError ? err.message : t('读取场景与资产失败', 'Failed to load scene and assets')
  } finally {
    if (!signal.aborted) busy.value = false
  }
}

watch(sessionKey, (session, _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  if (session) void loadWorkspace(controller.signal)
}, { immediate: true })
watch(projectLocation, origin => {
  vpLon.value ??= origin.longitude
  vpLat.value ??= origin.latitude
}, { immediate: true })

async function addSelectedAssetAsLayer() {
  if (!selectedAssetKey.value) return
  const [aId, aVer] = selectedAssetKey.value.split('@')
  const meta = assets.value.find(a => String(a.assetId) === aId && String(a.version) === aVer)
  if (!meta) return

  let kind: SpatialLayerSpec['kind'] = addKind.value
  let entryFileKey: string | undefined
  let bounds = extentBounds.value
  let verticalDatum: string | undefined
  let geoidOffsetM: number | undefined
  let credit: string | undefined
  let anchor: SpatialLayerSpec['anchor']

  try {
    if (meta.mediaType === 'application/vnd.is3.spatial-bundle+json') {
      const res = await api.readFile({ assetId: meta.assetId, version: meta.version })
      const manifest = await res.json() as { kind?: string; entryFileKey?: string }
      entryFileKey = manifest.entryFileKey
      if (manifest.kind === 'tileset_3d') kind = 'tileset3d'
      else if (manifest.kind === 'gltf_bundle') kind = 'model'
    } else if (meta.mediaType?.startsWith('model/gltf') || /\.(gltf|glb)$/i.test(meta.fileName ?? '')) {
      kind = 'model'
    } else if (meta.mediaType === 'application/json' && (kind === 'terrain' || meta.fileName?.includes('terrain'))) {
      const res = await api.readFile({ assetId: meta.assetId, version: meta.version })
      const doc = await res.json() as { kind?: string; bounds?: number[]; verticalDatum?: string; geoidOffsetM?: number; credit?: string }
      if (doc.kind === 'dem_terrain_grid') {
        kind = 'terrain'
        if (Array.isArray(doc.bounds) && doc.bounds.length === 4) bounds = doc.bounds as [number, number, number, number]
        verticalDatum = doc.verticalDatum
        geoidOffsetM = doc.geoidOffsetM
        credit = doc.credit
      }
    }
    if (kind === 'model' || kind === 'tileset3d') {
      try {
        const pose = await api.json<components['schemas']['R2SpatialModelRegistration']>(
          '/assets/{assetId}/versions/{version}/spatial-registration', { params: { assetId: aId, version: aVer } })
        anchor = pose.anchor
      } catch (failure) {
        if (!(failure instanceof PlatformError && failure.status === 404)) throw failure
        const origin = projectLocation.value
        if (kind === 'model' && origin.longitude != null && origin.latitude != null) {
          anchor = { longitude: origin.longitude, latitude: origin.latitude, heightM: origin.heightM,
            verticalDatum: project.activeProject?.spatial?.verticalDatum, headingDeg: 0, scale: 1 }
        }
      }
    }
    if (kind === 'tileset3d' && !entryFileKey)
      throw new Error(t('3D Tiles 资料包缺少入口文件。', 'The 3D Tiles bundle has no entry file.'))
    if (kind === 'imagery' && !bounds)
      throw new Error(t('请先登记影像的地理范围。', 'Register the imagery extent first.'))
  } catch (failure) {
    alertMsg.value = failure instanceof Error ? failure.message : t('无法读取图层资产。', 'Layer asset unavailable.')
    return
  }

  const spec: SpatialLayerSpec = {
    layerId: `${kind}-${meta.assetId}-${layers.value.length + 1}`,
    kind,
    name: addName.value.trim() || `${meta.assetId} v${meta.version}`,
    asset: { assetId: meta.assetId, version: meta.version },
    entryFileKey,
    visible: true,
    opacity: 1,
    bounds: (kind === 'imagery' || kind === 'terrain') ? bounds : undefined,
    anchor,
    verticalDatum,
    geoidOffsetM,
    credit: credit || `${meta.assetId} v${meta.version}`,
  }
  layers.value = [...layers.value, spec]
  addName.value = ''
  statusState.value = 'unsaved'
}

function removeLayer(idx: number) {
  layers.value = layers.value.filter((_, i) => i !== idx)
  statusState.value = 'unsaved'
}

function addViewpoint() {
  if (!vpName.value.trim() || vpLon.value == null || vpLat.value == null) return
  viewpoints.value = [...viewpoints.value, {
    id: 'vp-' + (viewpoints.value.length + 1),
    name: vpName.value.trim(),
    longitude: vpLon.value,
    latitude: vpLat.value,
    heightM: vpHeight.value,
    headingDeg: 0,
    pitchDeg: -35,
  }]
  vpName.value = ''
  statusState.value = 'unsaved'
}

function buildScenePayload(): Scene {
  const primary = layers.value.find(layer => layer.kind === 'model' || layer.kind === 'tileset3d')?.asset ?? layers.value[0]!.asset
  const { longitude, latitude } = projectLocation.value
  if (longitude == null || latitude == null || !rootObjectId.value)
    throw new Error(t('请先保存工程坐标基准与范围对象。', 'Save the project coordinate reference and scope object first.'))
  return {
    sceneId: sceneId.value.trim(),
    version: sceneVersion.value.trim(),
    sceneMode: 'spatial-layers',
    model: primary,
    gridVersion: 'SPATIAL-V1',
    layers: layers.value.map(l => l.layerId),
    breaksM: [],
    colorRamp: ['#3b82f6'],
    noData: -9999,
    rawUnit: 'm',
    timeField: 'simulationTime',
    objectId: rootObjectId.value,
    view: { crs: 'EPSG:4326', eye: [longitude, latitude, 800], target: [longitude, latitude, 0], fovDeg: 45 },
    scopeObjectIds: [rootObjectId.value],
    layerBindings: [],
    spatialLayers: layers.value,
    viewpoints: viewpoints.value,
    engineMode: 'builtin',
  }
}

async function saveDraft() {
  if (!canEdit.value || !layers.value.length || layers.value.length !== loadedLayers.value) return
  saving.value = true
  alertMsg.value = ''
  try {
    const payload = buildScenePayload()
    await api.json('/scenes/{sceneId}/versions', {
      method: 'POST',
      params: { sceneId: payload.sceneId },
      idempotencyKey: crypto.randomUUID(),
      body: payload,
    })
    statusState.value = 'draft'
    ElMessage.success(t(`纯空间场景草稿 ${payload.sceneId} v${payload.version} 已保存`, 'Spatial scene draft saved'))
    versions.value = await api.json<SceneVersionEntry[]>('/scenes').catch(() => versions.value)
  } catch (err) {
    alertMsg.value = err instanceof Error ? err.message : t('保存纯空间场景草稿失败', 'Failed to save spatial scene draft')
  } finally {
    saving.value = false
  }
}

async function publishSpatialScene() {
  if (!canEdit.value || statusState.value !== 'draft') return
  publishing.value = true
  alertMsg.value = ''
  try {
    await api.json('/scenes/{sceneId}/versions/{version}/publish', {
      method: 'POST',
      params: { sceneId: sceneId.value.trim(), version: sceneVersion.value.trim() },
      idempotencyKey: crypto.randomUUID(),
      body: { checkObjectId: rootObjectId.value },
    })
    statusState.value = 'published'
    ElMessage.success(t(`纯空间场景 ${sceneId.value} v${sceneVersion.value} 已直接发布！`, 'Spatial scene published!'))
    versions.value = await api.json<SceneVersionEntry[]>('/scenes').catch(() => versions.value)
  } catch (err) {
    alertMsg.value = err instanceof PlatformError ? err.message : t('发布纯空间场景失败', 'Failed to publish spatial scene')
  } finally {
    publishing.value = false
  }
}

function markDirty() {
  statusState.value = 'unsaved'
}
</script>

<template>
  <section class="spatial-studio" data-testid="p16-spatial-studio">
    <RoleActionGuard :required-roles="['project_admin']" action-label-zh="装配并发布纯空间多图层场景" action-label-en="assembling and publishing spatial-layer scenes" />
    <ElAlert v-if="alertMsg" type="error" :title="alertMsg" :closable="false" show-icon style="margin-bottom: 8px;" />

    <div class="spatial-stage">
      <SpatialLayerViewport ref="viewportRef" :layers="layers" :extent-bounds="extentBounds" :initial-viewpoint="viewpoints[0]"
        @loaded="loadedLayers = $event" @status="(state: string) => { if (state !== 'ready') loadedLayers = 0 }" />

      <FloatingGlassWing :title="t('纯空间图层装配 (cesium-layer-studio)', 'Spatial layers')">
        <div class="wing-stack">
          <div class="add-layer-box">
            <ElSelect v-model="selectedAssetKey" size="small" filterable :placeholder="t('选择已登记资产', 'Select registered asset')" style="width: 100%;" data-testid="p16-spatial-asset-select">
              <ElOption v-for="a in assets" :key="`${a.assetId}@${a.version}`" :value="`${a.assetId}@${a.version}`"
                :label="`${a.assetId} v${a.version}${a.fileName ? ' · ' + a.fileName : ''}`" />
            </ElSelect>
            <div class="row-2">
              <ElSelect v-model="addKind" size="small" data-testid="p16-spatial-kind-select">
                <ElOption value="terrain" :label="t('地形 (DEM)', 'Terrain')" />
                <ElOption value="imagery" :label="t('正射影像', 'Imagery')" />
                <ElOption value="model" :label="t('普通模型', 'Model')" />
                <ElOption value="tileset3d" :label="t('3D Tiles', '3D Tiles')" />
              </ElSelect>
              <ElInput v-model.trim="addName" size="small" :placeholder="t('图层名称', 'Layer name')" />
            </div>
            <ElButton size="small" type="primary" plain :disabled="!canEdit || !selectedAssetKey" data-testid="p16-spatial-add-layer" @click="addSelectedAssetAsLayer">
              {{ t('+ 添加空间图层', '+ Add spatial layer') }}
            </ElButton>
          </div>

          <ul class="layer-cards" data-testid="p16-spatial-layer-list">
            <li v-for="(layer, idx) in layers" :key="layer.layerId" class="layer-card">
              <div class="layer-card-head">
                <ElCheckbox v-model="layer.visible" :disabled="!canEdit" @change="markDirty">{{ layer.name }}</ElCheckbox>
                <ElTag size="small" effect="plain">{{ layer.kind }}</ElTag>
              </div>
              <small class="suite-muted"><code>{{ layer.asset.assetId }} v{{ layer.asset.version }}</code><template v-if="layer.geoidOffsetM != null"> · geoid {{ layer.geoidOffsetM }}m</template></small>
              <div v-if="layer.kind === 'imagery'" class="opacity-row">
                <span>{{ t('透明度', 'Opacity') }}</span>
                <ElSlider :model-value="Math.round((layer.opacity ?? 1) * 100)" :min="10" :max="100" size="small"
                  @update:model-value="(v: number | number[]) => { layer.opacity = (Array.isArray(v) ? v[0] : v) / 100; statusState = 'unsaved' }" />
              </div>
              <ElButton v-if="canEdit" link type="danger" size="small" @click="removeLayer(idx)">{{ t('移除', 'Remove') }}</ElButton>
            </li>
          </ul>
          <p v-if="!layers.length" class="suite-muted">{{ t('尚未添加空间图层，请从上方选择资产加入。', 'No layers yet. Add registered spatial assets above.') }}</p>
        </div>
      </FloatingGlassWing>

      <FloatingGlassWing side="right" :title="t('纯空间发布与视点', 'Publish & viewpoints')">
        <div class="wing-stack">
          <ElTag :type="statusState === 'published' ? 'success' : statusState === 'draft' ? 'warning' : 'info'" data-testid="p16-spatial-status">
            {{ statusState === 'published' ? t('纯空间场景已发布', 'Spatial scene published') : statusState === 'draft' ? t('草稿已保存 · 可直接发布', 'Draft saved · Ready to publish') : t('未保存更改', 'Unsaved changes') }}
          </ElTag>
          <ElForm label-position="top" size="small">
            <div class="row-2">
              <ElFormItem :label="t('场景编号', 'Scene ID')"><ElInput v-model.trim="sceneId" :disabled="!canEdit" data-testid="p16-spatial-scene-id" @input="markDirty" /></ElFormItem>
              <ElFormItem :label="t('版本号', 'Version')"><ElInput v-model.trim="sceneVersion" :disabled="!canEdit" data-testid="p16-spatial-scene-ver" @input="markDirty" /></ElFormItem>
            </div>
          </ElForm>

          <div class="publish-actions">
            <ElButton size="small" :loading="saving" :disabled="!canEdit || busy || !layers.length || loadedLayers !== layers.length || !rootObjectId" data-testid="p16-spatial-save-draft" @click="saveDraft">
              {{ t('核验并保存草稿', 'Verify and save draft') }}
            </ElButton>
            <ElButton size="small" type="primary" :loading="publishing" :disabled="!canEdit || statusState !== 'draft'" data-testid="p16-spatial-publish" @click="publishSpatialScene">
              {{ t('直接发布纯空间场景', 'Publish spatial scene') }}
            </ElButton>
          </div>

          <section class="vp-section">
            <strong>{{ t('命名视点', 'Named viewpoints') }}</strong>
            <div class="row-2">
              <ElInput v-model.trim="vpName" size="small" :placeholder="t('视点名称', 'Viewpoint name')" />
              <ElButton size="small" :disabled="!canEdit || !vpName" @click="addViewpoint">{{ t('添加', 'Add') }}</ElButton>
            </div>
            <div class="row-3">
              <ElInputNumber v-model="vpLon" size="small" :precision="4" :controls="false" />
              <ElInputNumber v-model="vpLat" size="small" :precision="4" :controls="false" />
              <ElInputNumber v-model="vpHeight" size="small" :min="50" :max="50000" :controls="false" />
            </div>
            <div class="vp-list">
              <ElButton v-for="vp in viewpoints" :key="vp.id" size="small" plain @click="viewportRef?.flyToViewpoint(vp)">
                {{ vp.name }}
              </ElButton>
            </div>
          </section>
        </div>
      </FloatingGlassWing>
    </div>
  </section>
</template>

<style scoped>
.spatial-studio { display: flex; flex-direction: column; height: 100%; min-height: 420px; }
.spatial-stage { position: relative; flex: 1; min-height: 380px; border: 1px solid var(--line); border-radius: 8px; overflow: hidden; }
.wing-stack { display: grid; gap: 10px; font-size: 12px; }
.add-layer-box { display: grid; gap: 6px; padding-bottom: 8px; border-bottom: 1px solid var(--line); }
.row-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px; }
.row-3 { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 4px; }
.layer-cards { list-style: none; margin: 0; padding: 0; display: grid; gap: 8px; max-height: 260px; overflow: auto; }
.layer-card { padding: 7px 8px; border: 1px solid var(--line); border-radius: 6px; background: var(--panel-raised); display: grid; gap: 4px; }
.layer-card-head { display: flex; align-items: center; justify-content: space-between; gap: 6px; }
.opacity-row { display: flex; align-items: center; gap: 8px; }
.opacity-row :deep(.el-slider) { flex: 1; }
.publish-actions { display: grid; gap: 6px; }
.publish-actions .el-button { margin: 0; }
.vp-section { display: grid; gap: 6px; padding-top: 8px; border-top: 1px solid var(--line); }
.vp-list { display: flex; flex-wrap: wrap; gap: 4px; }
.vp-list .el-button { margin: 0; }
</style>
