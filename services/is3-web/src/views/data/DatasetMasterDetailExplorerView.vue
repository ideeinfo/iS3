<script setup lang="ts">
import TypedAssetPreview from './TypedAssetPreview.vue'
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, ref, watch } from 'vue'
import { ElDrawer, ElForm, ElFormItem, ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import DataTemplateBar from '../../components/DataTemplateBar.vue'
import AssetBundleDrawer from './AssetBundleDrawer.vue'
import SpatialAssetUploadDrawer from './SpatialAssetUploadDrawer.vue'
import type { ObjectDataset } from '../../stores/projectSetup'
import { useWorkbench } from '../../workbench/context'
import { useClientList } from '../../workbench/useClientList'
import { assetCatalog, assetLabel, type FileMeta, type ListedObject } from '../projects/projectCatalog'

type AssetRow = Pick<FileMeta, 'assetId' | 'version'> & Partial<Pick<FileMeta, 'byteSize' | 'sha256' | 'fileName'>>
type Mode = 'assets' | 'objects'
type RecordRow = Record<string, unknown>
const { api, bearer, auth, project, locale, t } = useWorkbench()
const mode = ref<Mode>('assets')
watch(() => project.currentProjectId, id => {
  mode.value = sessionStorage.getItem('is3.data-explorer-mode.' + id) === 'objects' ? 'objects' : 'assets'
}, { immediate: true })

function setMode(value: Mode) {
  mode.value = value
  sessionStorage.setItem('is3.data-explorer-mode.' + project.currentProjectId, value)
}

const objects = ref<ListedObject[]>([])
const files = ref<FileMeta[]>([])
const selected = ref<AssetRow>()
const directoryRestricted = ref(false)
const directoryUnavailable = ref(false)
const directoryPending = ref(false)
const objectsState = ref<'loading' | 'available' | 'unavailable'>('loading')
const canBrowse = computed(() => auth.session?.allowedRoles.includes('viewer') || auth.session?.role === 'viewer' || auth.session?.role === 'operator')
const canUpload = computed(() => auth.session?.role === 'project_admin')
const assetRows = computed<AssetRow[]>(() => {
  if (files.value.length) return files.value
  if (canBrowse.value && directoryRestricted.value) {
    return project.setup?.referencedAssets ?? []
  }
  return []
})
const defaultAssetSort = { prop: 'name', order: 'ascending' } as const
const { query, page, pageSize, items: visibleAssets, total, sortBy, reset } = useClientList(assetRows, {
  text: row => [assetLabel(row), row.assetId, row.version],
  sortFields: {
    name: assetLabel,
    version: row => String(row.version),
    byteSize: row => row.byteSize ?? null,
  },
  defaultSort: defaultAssetSort,
})
const emptyCatalog = computed(() => query.value.trim()
  ? t('没有匹配的资产。', 'No assets match your search.')
  : t('当前工程没有可查看的资产，可点击右上角上传登记新资产。', 'No assets are visible for this project yet.'))
const focusedObject = ref('')
const objectQuery = ref('')
const visibleObjects = computed(() => {
  const search = objectQuery.value.trim().toLocaleLowerCase(locale.value)
  return objects.value.filter(item => [item.objectId, item.name].some(value => String(value).toLocaleLowerCase(locale.value).includes(search)))
})
const selectedObject = computed(() => objects.value.find(item => String(item.objectId) === focusedObject.value))
const datasetId = ref('')
const datasets = computed(() => project.setup?.objectDatasets ?? [])
const dataset = computed(() => datasets.value.find(item => item.id === datasetId.value))
const datasetRows = ref<RecordRow[]>([])
const datasetPending = ref(false)
const datasetError = ref(false)
const datasetCache = new Map<string, RecordRow[]>()
const objectRecords = computed(() => {
  const field = dataset.value?.objectField
  return field ? datasetRows.value.filter(row => String(row[field] ?? '') === focusedObject.value) : []
})
watch(datasets, items => {
  if (!items.some(item => item.id === datasetId.value)) datasetId.value = items[0]?.id ?? ''
}, { immediate: true })

function isRow(value: unknown): value is RecordRow {
  return !!value && typeof value === 'object' && !Array.isArray(value)
}

function formatCell(value: unknown, column: ObjectDataset['columns'][number]) {
  if (typeof value === 'number' && Number.isFinite(value)) {
    return value.toLocaleString(locale.value, { minimumFractionDigits: column.decimals, maximumFractionDigits: column.decimals })
  }
  return typeof value === 'string' && value.trim() || typeof value === 'boolean' ? String(value) : '—'
}

watch([bearer, dataset, mode, focusedObject], async ([session, config, activeMode, objectId], _, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  datasetRows.value = []
  datasetPending.value = false
  datasetError.value = false
  if (!session || !config || activeMode !== 'objects' || !objectId) return
  const key = JSON.stringify([session, config.asset, config.rowsField, config.objectField])
  const previous = datasetCache.get(key)
  if (previous) {
    datasetRows.value = previous
    return
  }
  datasetPending.value = true
  try {
    const response = await api.readFile(config.asset, controller.signal)
    const payload: unknown = await response.json()
    const rows = config.rowsField ? isRow(payload) ? payload[config.rowsField] : undefined : payload
    if (!Array.isArray(rows) || !rows.every(row => isRow(row)
      && (typeof row[config.objectField] === 'string' || typeof row[config.objectField] === 'number'))) {
      throw new Error('Invalid object dataset')
    }
    if (!controller.signal.aborted) {
      datasetCache.set(key, rows)
      datasetRows.value = rows
    }
  } catch {
    if (!controller.signal.aborted) datasetError.value = true
  } finally {
    if (!controller.signal.aborted) datasetPending.value = false
  }
})

const uploadOpen = ref(false)
const bundleOpen = ref(false)
const spatialUploadOpen = ref(false)
const uploading = ref(false)
const uploadError = ref('')
const uploadFile = ref<File | null>(null)
const uploadForm = ref({
  assetId: '',
  version: '',
  mediaType: '',
  scope: 'shared' as 'shared' | 'project' | 'private',
})
const uploadedMeta = ref<FileMeta>()
function openUpload() {
  uploadForm.value = { assetId: '', version: '', mediaType: '', scope: 'shared' }
  uploadFile.value = null
  uploadError.value = ''
  uploadedMeta.value = undefined
  uploadOpen.value = true
}

async function reloadDirectory(signal?: AbortSignal) {
  directoryPending.value = auth.session?.role === 'project_admin'
  objectsState.value = 'loading'
  const canReadObjects = auth.session?.allowedRoles.includes('viewer') || auth.session?.role === 'viewer'
  const [objectList, directory] = await Promise.allSettled([
    canReadObjects ? api.json<ListedObject[]>('/objects', { signal }) : Promise.resolve(null),
    auth.session?.role === 'project_admin'
      ? assetCatalog(api, signal ?? new AbortController().signal) : Promise.resolve(null),
  ])
  if (signal?.aborted) return
  if (objectList.status === 'fulfilled' && objectList.value) {
    objects.value = objectList.value
    objectsState.value = 'available'
  } else {
    objectsState.value = 'unavailable'
  }
  directoryPending.value = false
  if (directory.status === 'fulfilled' && directory.value) {
    files.value = directory.value
    directoryRestricted.value = false
    directoryUnavailable.value = false
  } else {
    directoryRestricted.value = true
    if (directory.status === 'rejected') {
      const reason: unknown = directory.reason
      directoryUnavailable.value = !(reason instanceof PlatformError && reason.status === 403)
    }
  }
}

watch(bearer, async (session, _, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  objects.value = []; files.value = []; selected.value = undefined
  directoryRestricted.value = false; directoryUnavailable.value = false
  focusedObject.value = ''; objectQuery.value = ''
  uploading.value = false; uploadOpen.value = false; uploadFile.value = null; uploadedMeta.value = undefined
  datasetCache.clear()
  directoryPending.value = false
  reset()
  if (!session) return
  await reloadDirectory(controller.signal)
}, { immediate: true })

function onPickUploadFile(event: Event) {
  const input = event.target as HTMLInputElement
  const picked = input.files?.[0] ?? null
  uploadFile.value = picked
  uploadError.value = ''
  if (picked) {
    if (picked.type) uploadForm.value.mediaType = picked.type
    else if (picked.name.endsWith('.json') || picked.name.endsWith('.geojson')) uploadForm.value.mediaType = 'application/json'
    else if (picked.name.endsWith('.gltf')) uploadForm.value.mediaType = 'model/gltf+json'
    else if (picked.name.endsWith('.glb')) uploadForm.value.mediaType = 'model/gltf-binary'
    else if (picked.name.endsWith('.asc') || picked.name.endsWith('.csv') || picked.name.endsWith('.txt')) uploadForm.value.mediaType = 'text/plain'
    else uploadForm.value.mediaType = 'application/octet-stream'
    if (!uploadForm.value.assetId.trim()) {
      uploadForm.value.assetId = picked.name.replace(/\.[^.]+$/, '').toUpperCase().replace(/[^A-Z0-9_-]/g, '-').replace(/^-+|-+$/g, '').slice(0, 32)
    }
  }
}

async function submitUpload() {
  if (!canUpload.value || uploading.value) return
  if (!uploadForm.value.assetId.trim() || !uploadForm.value.version.trim() || !uploadFile.value) {
    uploadError.value = t('请填写资产编号、版本号并选择待上传文件。', 'Fill asset ID, version, and choose a file.')
    return
  }
  uploading.value = true
  const session = bearer.value
  uploadError.value = ''
  uploadedMeta.value = undefined
  try {
    const meta = await api.uploadAsset(
      { assetId: uploadForm.value.assetId.trim(), version: uploadForm.value.version.trim() },
      uploadFile.value,
      { mediaType: uploadForm.value.mediaType.trim() || 'application/octet-stream', scope: uploadForm.value.scope, fileName: uploadFile.value.name },
    )
    if (session !== bearer.value) return
    uploadedMeta.value = meta
    addFile(meta)
    if (meta.assetId === 'PROJECT-SETUP') await project.reloadSetup()
    if (session === bearer.value) ElMessage.success(t(`资产 ${meta.assetId} v${meta.version} 已上传并完成 SHA-256 登记`, `Asset ${meta.assetId} v${meta.version} uploaded`))
  } catch (error) {
    if (session === bearer.value) uploadError.value = error instanceof PlatformError ? `${error.code} · ${error.message}`
      : t('资产上传失败，请重试。', 'Asset upload failed.')
  } finally {
    if (session === bearer.value) uploading.value = false
  }
}

function assetKey(asset: Pick<AssetRow, 'assetId' | 'version'>) {
  return JSON.stringify([String(asset.assetId), String(asset.version)])
}

function addFile(meta: FileMeta) {
  files.value = [meta, ...files.value.filter(file => assetKey(file) !== assetKey(meta))]
}

</script>

<template>
  <article class="case-page asset-workspace" data-testid="p06-page">
    <Teleport defer to="#is3-page-actions">
      <ElButton type="primary" size="small" :disabled="!canUpload" data-testid="p06-upload-open" @click="openUpload">
        {{ t('+ 上传登记资产', '+ Upload asset') }}
      </ElButton>
      <ElButton size="small" type="primary" :disabled="!canUpload" data-testid="p06-spatial-upload-open" @click="spatialUploadOpen = true">
        {{ t('+ 空间原件 / 目录续传', '+ Spatial / Directory Upload') }}
      </ElButton>
      <ElButton size="small" :disabled="!canUpload" data-testid="p06-bundle-open" @click="bundleOpen = true">
        {{ t('批量登记资料', 'Register asset bundle') }}
      </ElButton>
      <ElButton size="small" :type="mode === 'assets' ? 'primary' : 'default'" data-testid="p06-assets" :aria-pressed="mode === 'assets'" @click="setMode('assets')">{{ t('受控文件资产库', 'Controlled assets') }}</ElButton>
      <ElButton size="small" :type="mode === 'objects' ? 'primary' : 'default'" data-testid="p06-objects" :aria-pressed="mode === 'objects'" @click="setMode('objects')">{{ t('对象主从数据集', 'Object datasets') }}</ElButton>
    </Teleport>
    <RoleActionGuard
      :required-roles="['project_admin']"
      action-label-zh="上传并登记受控文件资产"
      action-label-en="uploading controlled assets"
    />
    <div v-if="mode === 'assets'" class="case-split">
      <section class="is3-panel case-panel">
        <div class="case-row" style="justify-content: space-between; margin-bottom: 8px;">
          <h2 style="margin: 0;">{{ t('资产目录', 'Asset catalog') }}</h2>
        </div>
        <div v-if="canBrowse || !directoryRestricted" class="asset-list-filters">
          <ElInput v-model="query" clearable class="is3-list-search" data-testid="p06-asset-search"
            :aria-label="t('搜索资产', 'Search assets')"
            :placeholder="t('搜索文件名或资产编号', 'Search by file name or asset ID')" />
          <ElTag v-if="directoryRestricted && canBrowse" type="info">{{ t('只读', 'Read only') }}</ElTag>
        </div>
        <ElAlert v-if="directoryUnavailable" type="warning" :closable="false" show-icon
          :title="t('完整资产目录暂时不可用。', 'The full asset catalog is temporarily unavailable.')" />
        <p v-if="directoryRestricted && canBrowse" class="case-caption">
          {{ t('可读取当前工程的受控文件。完整目录需集成权限。', 'Controlled files are available. The full catalog requires integration permission.') }}
        </p>
        <p v-if="directoryRestricted && !canBrowse" class="case-caption" role="status">
          {{ t('当前岗位没有资产读取权限。', 'The current role cannot read assets.') }}
        </p>
        <template v-else>
          <ViewportTable :key="bearer" v-loading="directoryPending" :data="visibleAssets" fill
           :default-sort="defaultAssetSort" :row-key="assetKey" :current-row-key="selected && assetKey(selected)"
            highlight-current-row :empty-text="directoryPending ? t('正在读取资产…', 'Loading assets…') : emptyCatalog"
            data-testid="p06-asset-table" @sort-change="sortBy">
            <ElTableColumn prop="name" sortable="custom" :label="t('名称与编号', 'Name and ID')" min-width="180">
              <template #default="{ row }">
                <ElButton class="asset-link" link type="primary" :data-testid="`p06-asset-${row.assetId}`"
                  :aria-pressed="selected?.assetId === String(row.assetId) && selected.version === String(row.version)"
                  @click="selected = row">
                  <span class="asset-name"><strong :title="assetLabel(row)">{{ assetLabel(row) }}</strong>
                    <code v-if="assetLabel(row) !== row.assetId">{{ row.assetId }}</code></span>
                </ElButton>
              </template>
            </ElTableColumn>
            <ElTableColumn prop="version" sortable="custom" :label="t('版本', 'Version')" min-width="82" />
            <ElTableColumn prop="byteSize" :sortable="!directoryRestricted && 'custom'" :label="t('字节数', 'Bytes')" min-width="90">
              <template #default="{ row }">{{ row.byteSize == null ? '—' : row.byteSize.toLocaleString(locale) }}</template>
            </ElTableColumn>
            <ElTableColumn prop="sha256" label="SHA-256" min-width="125" show-overflow-tooltip>
              <template #default="{ row }"><code>{{ row.sha256 ?? '—' }}</code></template>
            </ElTableColumn>
          </ViewportTable>
          <ElPagination v-model:current-page="page" v-model:page-size="pageSize" :total="total" :page-sizes="[10, 20, 50]"
            :pager-count="5" size="small" layout="total, sizes, ->, prev, pager, next" class="is3-list-pagination" data-testid="p06-asset-pagination" />
        </template>
      </section>
      <section class="is3-panel case-panel">
        <h2>{{ t('资产内容预览', 'Asset content preview') }}</h2>
        <TypedAssetPreview v-if="selected" :key="assetKey(selected)" :file="selected" />
        <p v-else class="case-caption">{{ t('选择资产以预览内容。', 'Select an asset to preview its contents.') }}</p>
      </section>
    </div>
    <div v-else class="case-split">
      <section class="is3-panel case-panel">
        <h2>{{ t('授权对象', 'Authorized objects') }}</h2>
        <ElInput v-model="objectQuery" clearable class="is3-list-search"
          :aria-label="t('搜索对象', 'Search objects')" :placeholder="t('搜索编号或名称', 'Search by ID or name')" />
        <ul class="dataset-objects">
          <li v-for="item in visibleObjects" :key="String(item.objectId)" :class="{ 'dataset-object-selected': focusedObject === String(item.objectId) }">
            <ElButton link :type="focusedObject === String(item.objectId) ? 'primary' : 'default'"
              :aria-pressed="focusedObject === String(item.objectId)"
              :data-testid="'p06-object-' + item.objectId" @click="focusedObject = String(item.objectId)">
              <span>{{ item.name }}</span><code>{{ item.objectId }}</code>
            </ElButton>
          </li>
        </ul>
        <p v-if="objectsState === 'loading'" class="case-caption" role="status">{{ t('正在读取对象…', 'Loading objects…') }}</p>
        <p v-else-if="objectsState === 'unavailable'" class="case-caption" role="status">{{ t('对象台账暂不可读。', 'The object registry is unavailable.') }}</p>
        <p v-else-if="!visibleObjects.length" class="case-caption" role="status">{{ t('没有匹配的对象。', 'No matching objects.') }}</p>
      </section>
      <section class="is3-panel case-panel" aria-live="polite">
        <h2>{{ dataset ? t(dataset.labelZh, dataset.labelEn) : t('关联数据集', 'Linked datasets') }}</h2>
        <div v-if="dataset" class="case-row dataset-source">
          <ElSelect v-if="datasets.length > 1" v-model="datasetId" :aria-label="t('数据集', 'Dataset')" class="is3-list-search">
            <ElOption v-for="item in datasets" :key="item.id" :value="item.id" :label="t(item.labelZh, item.labelEn)" />
          </ElSelect>
          <ElTag size="small" effect="plain">{{ dataset.asset.assetId }} · v{{ dataset.asset.version }}</ElTag>
        </div>
        <p v-if="!dataset" class="case-caption" data-testid="p06-dataset-empty">{{ t('当前工程未配置对象关联数据集。', 'The project has no configured object dataset.') }}</p>
        <p v-else-if="!selectedObject" class="case-caption">{{ t('选择对象查看关联数据。', 'Select an object to view its linked data.') }}</p>
        <p v-else-if="datasetPending" class="case-caption">{{ t('正在读取数据集…', 'Loading the dataset…') }}</p>
        <p v-else-if="datasetError" class="case-error" role="alert">{{ t('无法读取或识别所登记的数据集。', 'The registered dataset is unavailable or invalid.') }}</p>
        <template v-else>
          <p class="case-row"><strong>{{ selectedObject.name }}</strong><code>{{ focusedObject }}</code></p>
          <ViewportTable v-if="objectRecords.length" :data="objectRecords" class="dataset-table" data-testid="p06-dataset-table">
            <ElTableColumn v-for="column in dataset.columns" :key="column.field" :prop="column.field" sortable min-width="108"
              :label="t(column.labelZh, column.labelEn)">
              <template #header>
                <span class="dataset-column-heading">
                  <span>{{ t(column.labelZh, column.labelEn) }}</span>
                  <small v-if="column.unit" class="dataset-unit">{{ column.unit }}</small>
                </span>
              </template>
              <template #default="{ row }">{{ formatCell(row[column.field], column) }}</template>
            </ElTableColumn>
          </ViewportTable>
          <p v-else class="case-caption">{{ t('所选对象在该数据集中无记录。', 'There are no dataset records for this object.') }}</p>
        </template>
      </section>
    </div>

    <AssetBundleDrawer v-if="bundleOpen && canUpload" :key="auth.sessionContext" v-model="bundleOpen" :allowed="canUpload" @registered="addFile" />
    <SpatialAssetUploadDrawer v-if="spatialUploadOpen && canUpload" :key="'sp-' + auth.sessionContext" v-model="spatialUploadOpen" :allowed="canUpload" @registered="addFile" />
    <ElDrawer v-model="uploadOpen" :title="t('上传并登记受控文件资产', 'Upload Controlled Asset')" size="min(500px, 95vw)">
      <div style="margin-bottom: 12px;">
        <DataTemplateBar category="asset" />
      </div>
      <ElForm label-position="top" @submit.prevent="submitUpload">
        <ElFormItem :label="t('资产逻辑编号 (assetId)', 'Asset ID')" required>
          <ElInput v-model.trim="uploadForm.assetId" data-testid="p06-upload-id" />
        </ElFormItem>
        <ElFormItem :label="t('版本号 (version)', 'Version')" required>
          <ElInput v-model.trim="uploadForm.version" data-testid="p06-upload-version" />
        </ElFormItem>
        <ElFormItem :label="t('媒体类型 (Media Type)', 'Media Type')">
          <ElInput v-model.trim="uploadForm.mediaType" placeholder="application/json" data-testid="p06-upload-type" />
        </ElFormItem>
        <ElFormItem :label="t('共享范围 (Scope)', 'Scope')">
          <ElSelect v-model="uploadForm.scope" style="width: 100%;">
            <ElOption value="shared" :label="t('shared（项目共享，支持预览与三维调用）', 'shared (recommended)')" />
            <ElOption value="project" :label="t('project（仅当前项目内部）', 'project')" />
            <ElOption value="private" :label="t('private（受限访问）', 'private')" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('选择本地文件（模型/栅格/影像/JSON/GeoJSON）', 'Choose local file')" required>
          <input type="file" data-testid="p06-upload-file" @change="onPickUploadFile">
          <p v-if="uploadFile" class="case-caption" style="margin: 6px 0 0;">
            {{ uploadFile.name }} · {{ uploadFile.size.toLocaleString(locale) }} B
          </p>
        </ElFormItem>
        <ElAlert v-if="uploadError" :title="uploadError" type="error" show-icon :closable="false" style="margin-bottom: 10px;" />
        <ElAlert v-if="uploadedMeta" type="success" show-icon :closable="false" style="margin-bottom: 10px;" data-testid="p06-upload-success"
          :title="t(`上传成功：${uploadedMeta.assetId} v${uploadedMeta.version} (${uploadedMeta.byteSize} B)`, `Uploaded ${uploadedMeta.assetId} v${uploadedMeta.version}`)">
          <code style="font-size: 11px; word-break: break-all;">SHA-256: {{ uploadedMeta.sha256 }}</code>
        </ElAlert>
        <div class="case-row">
          <ElButton @click="uploadOpen = false">{{ t('关闭', 'Close') }}</ElButton>
          <ElButton type="primary" native-type="submit" :loading="uploading" :disabled="!canUpload || !uploadFile || !uploadForm.assetId || !uploadForm.version" data-testid="p06-upload-submit">
            {{ t('上传并计算 SHA-256 登记', 'Upload & register') }}
          </ElButton>
        </div>
      </ElForm>
    </ElDrawer>
  </article>
</template>

<style scoped>
.asset-link.el-button { height: auto; max-width: 100%; padding-block: 3px; line-height: 1.35; }
.asset-link :deep(> span) { min-width: 0; max-width: 100%; }
.asset-workspace .case-panel { min-width: 0; }
@media(min-width: 901px) {
  .asset-workspace { display: flex; flex-direction: column; min-height: 0; height: 100%; }
  .asset-workspace .case-split { flex: 1 1 0; min-height: 240px; }
  .asset-workspace .case-panel { display: flex; flex-direction: column; min-height: 0; overflow: auto; }
  .asset-workspace .case-panel > :not(.dataset-objects,.typed-preview) { flex-shrink: 0; }
  .asset-workspace .is3-list-pagination { margin-top: 0; }
}
@media(max-width: 900px) { .dataset-objects { max-height: 65dvh; } }

.asset-list-filters { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.asset-name { display: grid; gap: 2px; text-align: start; white-space: normal; overflow-wrap: anywhere; }
.asset-name code { color: var(--muted); font-size: 12px; }
.dataset-source { margin-bottom: 8px; }
.dataset-objects { list-style: none; padding: 0; margin: 8px 0 0; flex: 1; min-height: 0; overflow: auto; }
.dataset-objects li + li { border-top: 1px solid var(--line); }
.dataset-object-selected { background: var(--accent-soft); }
.dataset-objects .el-button { height: auto; min-height: 32px; width: 100%; justify-content: flex-start; white-space: normal; text-align: left; padding-inline: 8px; }
.dataset-object-selected .el-button { color: var(--accent); }
.dataset-objects .el-button :deep(span) { min-width: 0; overflow-wrap: anywhere; gap: 8px; }
.dataset-table :deep(th .cell) { display: flex; align-items: center; gap: 4px; }
.dataset-column-heading { min-width: 0; overflow-wrap: anywhere; }
.dataset-unit { display: block; color: var(--muted); }
</style>
