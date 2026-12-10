<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import {
  ElAlert, ElButton, ElCheckbox, ElForm, ElFormItem, ElInput, ElInputNumber,
  ElMessage, ElOption, ElSelect, ElSlider, ElTag,
} from 'element-plus'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { assetCatalog, type FileMeta } from '../projects/projectCatalog'
import SpatialLayerViewport, { type SceneViewpoint, type SpatialLayerSpec } from './SpatialLayerViewport.vue'

type Scene = components['schemas']['Scene']
type SceneVersionEntry = components['schemas']['SceneVersionEntry']

const { api, auth, project, t } = useWorkbench()
const viewportRef = ref<InstanceType<typeof SpatialLayerViewport>>()

const canEdit = computed(() => auth.session?.role === 'project_admin')
const rootObjectId = computed(() => {
  const doc = project.setupDocument as Record<string, unknown> | undefined
  const reg = doc?.registry as Record<string, unknown> | undefined
  return String(reg?.rootObjectId ?? 'AREA-01')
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
const vpLon = ref(extentBounds.value ? Number(((extentBounds.value[0] + extentBounds.value[2]) / 2).toFixed(6)) : 120.2)
const vpLat = ref(extentBounds.value ? Number(((extentBounds.value[1] + extentBounds.value[3]) / 2).toFixed(6)) : 30.2)
const vpHeight = ref(650)

async function loadWorkspace() {
  busy.value = true
  alertMsg.value = ''
  try {
    const [catalog, sceneList] = await Promise.all([
      canEdit.value ? assetCatalog(api, new AbortController().signal).catch(() => []) : Promise.resolve([]),
      api.json<SceneVersionEntry[]>('/scenes').catch(() => []),
    ])
    assets.value = catalog
    versions.value = sceneList
    const spatialRef = (project.setupDocument as Record<string, unknown> | undefined)?.spatialScene as { sceneId?: string; version?: string } | undefined
    const targetEntry = (spatialRef?.sceneId && spatialRef?.version
      ? sceneList.find(s => s.sceneId === spatialRef.sceneId && s.version === spatialRef.version)
      : undefined) ?? sceneList.find(s => s.state === 'published') ?? sceneList[0]
    if (targetEntry) {
      sceneId.value = targetEntry.sceneId
      sceneVersion.value = targetEntry.version
      statusState.value = targetEntry.state === 'published' ? 'published' : 'draft'
      const loaded = await api.json<Scene>('/scenes/{sceneId}/versions/{version}', {
        params: { sceneId: targetEntry.sceneId, version: targetEntry.version },
      })
      layers.value = loaded.spatialLayers ? loaded.spatialLayers.map(l => ({ ...l })) : []
      viewpoints.value = loaded.viewpoints ? loaded.viewpoints.map(v => ({ ...v })) : []
    }
  } catch (err) {
    alertMsg.value = err instanceof PlatformError ? err.message : t('读取场景与资产失败', 'Failed to load scene and assets')
  } finally {
    busy.value = false
  }
}

watch(() => project.currentProjectId, () => { void loadWorkspace() }, { immediate: true })
onMounted(() => { void loadWorkspace() })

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

  try {
    if (meta.mediaType === 'application/vnd.is3.spatial-bundle+json') {
      const res = await api.readFile({ assetId: meta.assetId, version: meta.version })
      const manifest = await res.json() as { kind?: string; entryFileKey?: string }
      entryFileKey = manifest.entryFileKey
      if (manifest.kind === 'tileset_3d') kind = 'tileset3d'
      else if (manifest.kind === 'gltf_bundle') kind = 'model'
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
  } catch {
    // fallback to selected kind
  }

  const centerLon = bounds ? Number(((bounds[0] + bounds[2]) / 2).toFixed(6)) : vpLon.value
  const centerLat = bounds ? Number(((bounds[1] + bounds[3]) / 2).toFixed(6)) : vpLat.value

  const spec: SpatialLayerSpec = {
    layerId: `${kind}-${meta.assetId}-${layers.value.length + 1}`,
    kind,
    name: addName.value.trim() || `${meta.assetId} v${meta.version}`,
    asset: { assetId: meta.assetId, version: meta.version },
    entryFileKey,
    visible: true,
    opacity: 1,
    bounds: (kind === 'imagery' || kind === 'terrain') ? bounds : undefined,
    anchor: (kind === 'model' || kind === 'tileset3d')
      ? { longitude: centerLon, latitude: centerLat, heightM: 0, headingDeg: 0, scale: 1, verticalDatum: 'EGM2008', geoidOffsetM: 0 }
      : undefined,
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
  if (!vpName.value.trim()) return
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
  const primary = layers.value[0]?.asset ?? { assetId: assets.value[0]?.assetId ?? 'PROJECT-SETUP', version: assets.value[0]?.version ?? '1' }
  const b = extentBounds.value
  const lon = b ? (b[0] + b[2]) / 2 : 120.2
  const lat = b ? (b[1] + b[3]) / 2 : 30.2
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
    view: { crs: 'EPSG:4326', eye: [lon, lat, 800], target: [lon, lat, 0], fovDeg: 45 },
    scopeObjectIds: [rootObjectId.value],
    layerBindings: [],
    spatialLayers: layers.value,
    viewpoints: viewpoints.value,
    engineMode: 'builtin',
  }
}

async function saveDraft() {
  if (!canEdit.value || !layers.value.length) return
  saving.value = true
  alertMsg.value = ''
  try {
    const payload = buildScenePayload()
    await api.json('/scenes/{sceneId}/versions', {
      method: 'POST',
      params: { sceneId: payload.sceneId },
      idempotencyKey: `spatial-save-${payload.sceneId}-${payload.version}-${Date.now()}`,
      body: payload,
    })
    statusState.value = 'draft'
    ElMessage.success(t(`纯空间场景草稿 ${payload.sceneId} v${payload.version} 已保存`, 'Spatial scene draft saved'))
    versions.value = await api.json<SceneVersionEntry[]>('/scenes').catch(() => versions.value)
  } catch (err) {
    alertMsg.value = err instanceof PlatformError ? err.message : t('保存纯空间场景草稿失败', 'Failed to save spatial scene draft')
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
      idempotencyKey: `spatial-pub-${sceneId.value}-${sceneVersion.value}-${Date.now()}`,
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

async function bindToProjectSetupAndPublish() {
  if (!canEdit.value || statusState.value !== 'published') return
  publishing.value = true
  alertMsg.value = ''
  try {
    const base = structuredClone((project.setupDocument ?? {}) as Record<string, unknown>)
    base.spatialScene = { sceneId: sceneId.value.trim(), version: sceneVersion.value.trim() }
    const refs = Array.isArray(base.referencedAssets) ? [...(base.referencedAssets as { assetId: string; version: string }[])] : []
    for (const l of layers.value) {
      if (!refs.some(r => r.assetId === l.asset.assetId && r.version === l.asset.version)) {
        refs.push({ assetId: l.asset.assetId, version: l.asset.version })
      }
    }
    base.referencedAssets = refs
    const ver = `spatial-${sceneId.value.trim()}-v${sceneVersion.value.trim()}-${Date.now().toString(36)}`
    await api.json('/project-setup/publications', {
      method: 'POST',
      body: {
        version: ver,
        expectedGeneration: project.setupState?.generation ?? 1,
        note: `绑定纯空间场景 ${sceneId.value.trim()} v${sceneVersion.value.trim()}`,
        document: base,
      },
    })
    await project.reloadSetup()
    ElMessage.success(t(`工程配置修订 ${ver} 已发布并生效，可在 P17 驾驶舱查看。`, `Project setup ${ver} published.`))
  } catch (err) {
    alertMsg.value = err instanceof PlatformError ? err.message : t('绑定工程修订失败', 'Failed to publish project setup')
  } finally {
    publishing.value = false
  }
}
</script>

<template>
  <section class="spatial-studio" data-testid="p16-spatial-studio">
    <RoleActionGuard :required-roles="['project_admin']" action-label-zh="装配并发布纯空间多图层场景" action-label-en="assembling and publishing spatial-layer scenes" />
    <ElAlert v-if="alertMsg" type="error" :title="alertMsg" :closable="false" show-icon style="margin-bottom: 8px;" />

    <div class="spatial-stage">
      <SpatialLayerViewport ref="viewportRef" :layers="layers" :extent-bounds="extentBounds" :initial-viewpoint="viewpoints[0]" />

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
                <ElCheckbox v-model="layer.visible">{{ layer.name }}</ElCheckbox>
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
              <ElFormItem :label="t('场景编号', 'Scene ID')"><ElInput v-model.trim="sceneId" data-testid="p16-spatial-scene-id" /></ElFormItem>
              <ElFormItem :label="t('版本号', 'Version')"><ElInput v-model.trim="sceneVersion" data-testid="p16-spatial-scene-ver" /></ElFormItem>
            </div>
          </ElForm>

          <div class="publish-actions">
            <ElButton size="small" :loading="saving" :disabled="!canEdit || !layers.length" data-testid="p16-spatial-save-draft" @click="saveDraft">
              {{ t('保存场景草稿', 'Save scene draft') }}
            </ElButton>
            <ElButton size="small" type="primary" :loading="publishing" :disabled="!canEdit || statusState !== 'draft'" data-testid="p16-spatial-publish" @click="publishSpatialScene">
              {{ t('直接发布纯空间场景', 'Publish spatial scene') }}
            </ElButton>
            <ElButton size="small" type="success" plain :loading="publishing" :disabled="!canEdit || statusState !== 'published'" data-testid="p16-spatial-bind-setup" @click="bindToProjectSetupAndPublish">
              {{ t('发布为当前工程生效场景', 'Activate on project setup') }}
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
