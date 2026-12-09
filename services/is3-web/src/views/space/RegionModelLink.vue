<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import type { SpatialRegionBinding } from '../../stores/projectSetup'
import { useWorkbench } from '../../workbench/context'
import { assetLabel, type FileMeta, type ListedObject } from '../projects/projectCatalog'
import { versionKey, type SelectedModel } from './modelDirectory'

const props = defineProps<{ model: SelectedModel; files: FileMeta[] }>()
const emit = defineEmits<{ close: [] }>()
const { api, auth, project, t } = useWorkbench()
const objects = ref<ListedObject[]>([])
const regionId = ref('')
const boundaryKey = ref('')
const footprintsKey = ref('')
const field = ref('')
const terrainKey = ref('')
const datum = ref('')
const depthKey = ref('')
const time = ref('')
const links = ref<SpatialRegionBinding['objects']>([])
const loading = ref(false)
const loadingFeatures = ref(false)
const busy = ref(false)
const issue = ref('')
const featureIssue = ref('')
const conflict = ref(false)
const retry = ref(0)
const retryFeatures = ref(0)
const featureIndex = ref(new Map<string, string[]>())
const canEdit = computed(() => auth.session?.role === 'project_admin')
const configured = computed(() => project.setupDocument?.spatialRegions ?? [])
const current = computed(() => configured.value.find(row => row.objectId === regionId.value))
const objectMap = computed(() => new Map(objects.value.map(row => [row.objectId, row])))
const regions = computed(() => objects.value.filter(row => row.kind === 'area' && (canEdit.value
  || configured.value.some(link => link.objectId === row.objectId && versionKey(link.model) === versionKey(props.model)))))
const optionsByRef = computed(() => new Map(props.files.map(asset => [versionKey(asset), asset])))
const vectorFiles = computed(() => props.files.filter(asset => /^application\/geo\+json(?:;|$)/i.test(asset.mediaType)
  || /\.geojson$/i.test(asset.fileName ?? '')))
const rasterFiles = computed(() => props.files.filter(asset => /^(image\/(geo)?tiff|application\/geotiff)(?:;|$)/i.test(asset.mediaType)))
const features = computed(() => featureIndex.value.get(field.value) ?? [])
const featureOptions = computed(() => features.value.map(value => ({ label: value, value })))
const linkKinds = new Set(['area', 'facility', 'entrance', 'component'])
function withinRegion(item: ListedObject) {
  const seen = new Set<string>()
  let parent: string | null | undefined = item.parentId
  while (parent && !seen.has(parent)) {
    if (parent === regionId.value) return true
    seen.add(parent)
    parent = objectMap.value.get(parent)?.parentId
  }
  return false
}
const childObjects = computed(() => objects.value.filter(row => row.objectId !== regionId.value
  && linkKinds.has(row.kind) && withinRegion(row)))
const queryReady = computed(() => canEdit.value && !!project.setupState && !!project.setupDocument
  && project.setupReady && !loading.value && !loadingFeatures.value && !busy.value && !conflict.value)
const canSave = computed(() => queryReady.value && regions.value.some(row => row.objectId === regionId.value)
  && boundaryKey.value && footprintsKey.value && terrainKey.value && featureIndex.value.has(field.value) && datum.value.trim()
  && (!depthKey.value || Number.isFinite(Date.parse(time.value)))
  && links.value.every(row => childObjects.value.some(item => item.objectId === row.objectId) && row.featureIds.length
    && row.featureIds.every(id => features.value.includes(id))) && new Set(links.value.map(row => row.objectId)).size === links.value.length)
const replacement = computed(() => current.value && versionKey(current.value.model) !== versionKey(props.model))
const assetRef = (key: string) => {
  const asset = optionsByRef.value.get(key)
  return asset ? { assetId: asset.assetId, version: asset.version } : undefined
}
const label = (row: FileMeta) => `${assetLabel(row)} · ${row.assetId} v${row.version}`

watch(() => auth.sessionContext, () => emit('close'))
watch(retry, async (_, __, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  loading.value = true
  try {
    const listed = await api.json<ListedObject[]>('/objects', { signal: controller.signal })
    if (!controller.signal.aborted) objects.value = listed
  } catch (failure) {
    if (!controller.signal.aborted) issue.value = describe(failure)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, {immediate: true})

function applyCurrent() {
  const value = current.value
  boundaryKey.value = value ? versionKey(value.boundary) : ''
  footprintsKey.value = value ? versionKey(value.footprints) : ''
  field.value = value?.featureIdField ?? ''
  terrainKey.value = value ? versionKey(value.terrain) : ''
  datum.value = value?.verticalDatum ?? ''
  depthKey.value = value?.depth ? versionKey(value.depth.asset) : ''
  const sample = value?.depth && new Date(value.depth.sampledAt)
  time.value = sample && Number.isFinite(sample.getTime())
    ? new Date(sample.getTime() - sample.getTimezoneOffset() * 60000).toISOString().slice(0, 16) : ''
  links.value = value?.objects.map(row => ({...row, featureIds: [...row.featureIds]})) ?? []
}
watch(regionId, applyCurrent)
function changedFootprints() {
  field.value = ''
  links.value.forEach(row => row.featureIds = [])
}
watch([footprintsKey, retryFeatures], async ([key], __, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  featureIssue.value = ''
  featureIndex.value = new Map()
  loadingFeatures.value = false
  const ref = assetRef(key)
  if (!ref || !canEdit.value) return
  loadingFeatures.value = true
  try {
    const response = await api.readFile(ref, controller.signal)
    const data = await response.json() as { type: string; features?: { id?: unknown; properties?: Record<string, unknown> }[] }
    if (data.type !== 'FeatureCollection' || !Array.isArray(data.features) || !data.features.length)
      throw new Error('Invalid feature collection')
    const fields = ['$id', ...Object.keys(data.features[0].properties ?? {})]
    const next = new Map<string, string[]>()
    for (const key of fields) {
      const values = data.features.map(item => {
        const value = key === '$id' ? item.id : item.properties?.[key]
        return typeof value === 'string' || Number.isSafeInteger(value) ? String(value).trim() : ''
      })
      if (values.every(value => value && value.length <= 128) && new Set(values).size === values.length) next.set(key, values)
    }
    if (controller.signal.aborted) return
    featureIndex.value = next
    if (!next.size) featureIssue.value = t('建筑轮廓没有完整且唯一的要素编号字段。', 'No field gives every footprint a unique ID.')
  } catch {
    if (!controller.signal.aborted) featureIssue.value = t('建筑轮廓读取失败。', 'Could not read building footprints.')
  } finally {
    if (!controller.signal.aborted) loadingFeatures.value = false
  }
})
function describe(error: unknown) {
  return error instanceof PlatformError ? error.message : t('关联资料读取或保存失败。', 'Could not load or save the model links.')
}

async function reload() {
  issue.value = ''
  await project.reloadSetup()
  conflict.value = !!project.setupError
  applyCurrent()
  retry.value++
}

async function save() {
  if (!canSave.value || !project.setupState || !project.setupDocument) return
  const boundary = assetRef(boundaryKey.value), footprints = assetRef(footprintsKey.value), terrain = assetRef(terrainKey.value)
  const depth = assetRef(depthKey.value)
  if (!boundary || !footprints || !terrain || depthKey.value && !depth) return
  const region: SpatialRegionBinding = {
    objectId: regionId.value, model: { assetId: props.model.assetId, version: props.model.version },
    boundary, footprints, featureIdField: field.value, terrain, verticalDatum: datum.value.trim(),
    objects: links.value.map(row => ({ objectId: row.objectId, featureIds: [...row.featureIds] })),
    ...(depth ? { depth: { asset: depth, sampledAt: new Date(time.value).toISOString() } } : {}),
  }
  const configuration = { ...project.setupDocument, spatialRegions: [...configured.value.filter(row => row.objectId !== region.objectId), region] }
  const version = 'spatial-region-' + crypto.randomUUID()
  const options = { method: 'POST' as const, body: { version, expectedGeneration: project.setupState.generation, configuration } }
  const session = auth.sessionContext
  issue.value = ''
  busy.value = true
  let publishing = false
  try {
    const check = await api.json<components['schemas']['SetupCheck']>('/project-setup/preview', options)
    if (!check.valid) {
      issue.value = check.issues.map(item => item.message).join(' · ')
      return
    }
    publishing = true
    await api.json('/project-setup/publications', options)
    await project.reloadSetup()
    if (session !== auth.sessionContext) return
    if (project.setupState.currentVersion !== version) {
      conflict.value = true
      issue.value = t('已提交发布，请重新读取生效修订。', 'Publication was submitted. Reload the active revision.')
      return
    }
    ElMessage.success(t('区域模型关联已发布。', 'Regional model links published.'))
    emit('close')
  } catch (error) {
    if (session !== auth.sessionContext) return
    conflict.value = error instanceof PlatformError && (error.status === 409 || publishing && error.status >= 500)
    issue.value = describe(error)
  } finally { busy.value = false }
}
</script>

<template>
  <ElDialog :model-value="true" :title="t('区域计算模型', 'Regional analysis model')" width="min(48rem, calc(100% - 24px))"
    :show-close="!busy" :close-on-click-modal="false" :close-on-press-escape="!busy" @close="emit('close')">
    <div class="region-editor" data-testid="spatial-link-form">
      <div class="spatial-model-card">
        <small>{{ t('已选模型', 'Selected model') }}</small>
        <strong>{{ t(model.labelZh, model.labelEn) }}</strong>
        <code>{{ model.assetId }} · v{{ model.version }}</code>
      </div>
      <p v-if="!canEdit" class="case-caption">{{ t('工程与数据管理员可保存关联。', 'Project administrators can save links.') }}</p>
      <ElAlert v-if="issue" type="error" :closable="false" role="alert" :title="issue">
        <ElButton v-if="conflict || !objects.length" size="small" @click="reload">{{ t('重新读取', 'Reload') }}</ElButton>
      </ElAlert>
      <p v-if="loading" role="status">{{ t('正在读取工程对象…', 'Loading engineering objects…') }}</p>
      <p v-else-if="!regions.length && !issue" role="status">{{ t('暂无可关联的区域。', 'No regions are available.') }}</p>
      <ElAlert v-if="canEdit && !loading && (!vectorFiles.length || !rasterFiles.length)" type="info" :closable="false"
        :title="t('先在资产库登记边界、建筑轮廓 GeoJSON 和米制 GeoTIFF。', 'Register boundary and footprint GeoJSON and metric GeoTIFF in the asset library first.')">
        <RouterLink :to="{ name: 'P06' }">{{ t('打开资产库', 'Open asset library') }}</RouterLink>
      </ElAlert>
      <ElForm label-position="top" @submit.prevent>
        <div class="spatial-fields">
          <ElFormItem :label="t('目标区域', 'Target region')">
            <ElSelect v-model="regionId" filterable :disabled="loading || busy || conflict" data-testid="spatial-link-region">
              <ElOption v-for="row in regions" :key="row.objectId" :value="row.objectId" :label="row.name + ' (' + row.objectId + ')'" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('范围边界', 'Region boundary')">
            <ElSelect v-model="boundaryKey" filterable :disabled="!canEdit || busy || conflict" data-testid="spatial-link-boundary" :placeholder="!canEdit && current ? current.boundary.assetId + ' v' + current.boundary.version : t('请选择', 'Select')">
              <ElOption v-for="asset in vectorFiles" :key="versionKey(asset)" :value="versionKey(asset)" :label="label(asset)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('建筑轮廓', 'Building footprints')">
            <ElSelect v-model="footprintsKey" filterable :disabled="!canEdit || busy || conflict" @change="changedFootprints"
              data-testid="spatial-link-footprints" :placeholder="!canEdit && current ? current.footprints.assetId + ' v' + current.footprints.version : t('请选择', 'Select')">
              <ElOption v-for="asset in vectorFiles" :key="versionKey(asset)" :value="versionKey(asset)" :label="label(asset)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('要素编号字段', 'Feature ID field')">
            <ElSelect v-model="field" filterable :loading="loadingFeatures" :disabled="!canEdit || busy || conflict || !featureIndex.size"
              data-testid="spatial-link-field" @change="links.forEach(row => row.featureIds = [])">
              <ElOption v-for="name in featureIndex.keys()" :key="name" :value="name" :label="name" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('地形栅格', 'Terrain raster')">
            <ElSelect v-model="terrainKey" filterable :disabled="!canEdit || busy || conflict" data-testid="spatial-link-terrain"
              :placeholder="!canEdit && current ? current.terrain.assetId + ' v' + current.terrain.version : t('请选择', 'Select')">
              <ElOption v-for="asset in rasterFiles" :key="versionKey(asset)" :value="versionKey(asset)" :label="label(asset)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('高程基准', 'Vertical datum')">
            <ElInput v-model.trim="datum" :disabled="!canEdit || busy || conflict" maxlength="128" data-testid="spatial-link-datum" />
          </ElFormItem>
          <ElFormItem :label="t('水深栅格（可选）', 'Depth raster (optional)')">
            <ElSelect v-model="depthKey" clearable filterable :disabled="!canEdit || busy || conflict" data-testid="spatial-link-depth"
              :placeholder="!canEdit && current?.depth ? current.depth.asset.assetId + ' v' + current.depth.asset.version : t('请选择', 'Select')">
              <ElOption v-for="asset in rasterFiles" :key="versionKey(asset)" :value="versionKey(asset)" :label="label(asset)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem v-if="depthKey" :label="t('水深时刻（本地）', 'Depth timestamp (local)')">
            <ElInput v-model="time" type="datetime-local" :disabled="!canEdit || busy || conflict" data-testid="spatial-link-time" />
          </ElFormItem>
        </div>
        <ElAlert v-if="featureIssue" type="warning" :closable="false" :title="featureIssue">
          <ElButton size="small" @click="retryFeatures++">{{ t('重试', 'Retry') }}</ElButton>
        </ElAlert>
        <ElAlert v-if="replacement" type="info" :closable="false" :title="t('该区域当前绑定的模型', 'Currently linked regional model') + ' · ' + current?.model.assetId + ' v' + current?.model.version" />
        <div class="spatial-object-heading">
          <strong>{{ t('建筑要素关联', 'Building feature links') }}</strong>
          <ElButton v-if="canEdit" size="small" :disabled="!queryReady || !regions.some(row => row.objectId === regionId) || !features.length || !childObjects.length || links.length >= 128"
            data-testid="spatial-link-add" @click="links.push({ objectId: '', featureIds: [] })">{{ t('添加对象关联', 'Add object link') }}</ElButton>
        </div>
        <p v-if="regionId && !childObjects.length" class="case-caption">{{ t('该区域暂无可关联的下级对象。', 'This region has no child objects to link.') }}</p>
        <div v-for="(row, index) in links" :key="index" class="spatial-link-row" data-testid="spatial-link-row">
          <ElFormItem :label="t('工程对象', 'Engineering object')">
            <ElSelect v-model="row.objectId" filterable :disabled="!canEdit || busy || conflict" data-testid="spatial-link-object">
              <ElOption v-for="item in childObjects" :key="item.objectId" :value="item.objectId" :label="item.name + ' (' + item.objectId + ')'"
                :disabled="links.some(other => other !== row && other.objectId === item.objectId)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('建筑要素', 'Building features')">
            <ElSelectV2 v-model="row.featureIds" multiple filterable collapse-tags :multiple-limit="64" data-testid="spatial-link-features"
              :options="featureOptions" :disabled="!canEdit || busy || conflict || loadingFeatures || !features.length"
              :placeholder="t('搜索要素编号', 'Find feature IDs')" />
          </ElFormItem>
          <ElButton v-if="canEdit" text type="danger" size="small" :disabled="busy || conflict" @click="links.splice(index, 1)">{{ t('移除', 'Remove') }}</ElButton>
        </div>
      </ElForm>
    </div>
    <template #footer>
      <ElButton :disabled="busy" @click="emit('close')">{{ t('关闭', 'Close') }}</ElButton>
      <ElButton type="primary" :loading="busy" :disabled="!canSave" data-testid="spatial-link-save"
        @click="save">{{ t('发布关联', 'Publish links') }}</ElButton>
    </template>
  </ElDialog>
</template>

<style scoped>
.region-editor { display: grid; gap: 12px; max-height: min(67dvh, 52rem); overflow: auto; padding-inline: 2px 7px; color: var(--text); }
.spatial-model-card { display: grid; gap: 4px; border: 1px solid var(--line); border-radius: 8px; padding: 12px; background: var(--el-fill-color-lighter); overflow-wrap: anywhere; }
.spatial-model-card small { color: var(--muted); }
.spatial-fields, .spatial-link-row { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.spatial-link-row { grid-template-columns: minmax(0, 1fr) minmax(0, 1fr) auto; align-items: end; padding: 10px 0; border-top: 1px solid var(--line); }
.spatial-object-heading { display: flex; align-items: center; justify-content: space-between; gap: 10px; padding: 9px 0; }
.region-editor :deep(.el-form-item), .region-editor p { margin: 0; }
.region-editor :deep(.el-select) { width: 100%; min-width: 0; }
@media (max-width: 580px) { .spatial-fields, .spatial-link-row { grid-template-columns: minmax(0, 1fr); } }
</style>
