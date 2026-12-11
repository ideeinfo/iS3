<script setup lang="ts">
import TypedAssetPreview from './TypedAssetPreview.vue'
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, ref, watch } from 'vue'
import { ElDropdown, ElDropdownItem, ElDropdownMenu, ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import { r1Error, resourceReferences, type ResourceReference } from '../../api/r1Errors'
import ReferenceBlockDialog from '../../components/common/ReferenceBlockDialog.vue'
import type { components } from '../../generated/platform.openapi'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import AssetBundleDrawer from './AssetBundleDrawer.vue'
import BusinessDataPanel from './BusinessDataPanel.vue'
import UnifiedProjectFileDrawer from './UnifiedProjectFileDrawer.vue'
import { classifyAssetRow, type ProjectFileCategory } from '../../utils/fileTypeDetector'
import type { ObjectDataset } from '../../stores/projectSetup'
import { useWorkbench } from '../../workbench/context'
import { useClientList } from '../../workbench/useClientList'
import { assetCatalog, assetLabel, type FileMeta, type ListedObject } from '../projects/projectCatalog'

type AssetRow = Pick<FileMeta, 'assetId' | 'version'> & Partial<Omit<FileMeta, 'assetId' | 'version'>>
type Mode = 'assets' | 'objects' | 'business'
type RecordRow = Record<string, unknown>
const { api, bearer, auth, project, locale, t } = useWorkbench()
const mode = ref<Mode>('assets')
watch(() => project.currentProjectId, id => {
  const saved = sessionStorage.getItem('is3.data-explorer-mode.' + id)
  mode.value = saved === 'objects' || saved === 'business' ? saved : 'assets'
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
const canCreateFolder = computed(() => canUpload.value || auth.session?.role === 'iot_engineer')
type Folder = components['schemas']['R1AssetFolder']
type Storage = components['schemas']['R1StorageStatus']
const folders = ref<Folder[]>([])
const folderPath = ref('/')
const storage = ref<Storage>()
const storageFailed = ref(false)
const recycle = ref(false)
const recycled = ref<FileMeta[]>([])
const folderOpen = ref(false)
const folderName = ref('')
const folderError = ref('')
const assetEdit = ref<{ file: AssetRow; filename: string; folderPath: string; tags: string }>()
const assetError = ref('')
const assetPending = ref(false)
const recycleTarget = ref<AssetRow>()
const references = ref<ResourceReference[]>([])
const referenceMessage = ref('')
const blocked = ref(false)
const folderTree = computed(() => {
  type Item = Folder & { children: Item[] }
  const nodes = new Map<string, Item>(folders.value.map(folder => [String(folder.folderPath), { ...folder, children: [] }]))
  const root = nodes.get('/')
  if (!root) return []
  for (const entry of nodes.values()) {
    if (entry.folderPath === '/') continue
    const parent = entry.folderPath.slice(0, entry.folderPath.lastIndexOf('/')) || '/'
    nodes.get(parent)?.children.push(entry)
  }
  return [root]
})
const breadcrumbs = computed(() => {
  let path = ''
  return folderPath.value.split('/').filter(Boolean).map(part => {
    path += '/' + part
    const folder = folders.value.find(item => String(item.folderPath) === path)
    return { path, name: folder?.displayName || part }
  })
})

function selectFolder(path: string) {
  folderPath.value = String(path)
  selected.value = undefined
  page.value = 1
}

async function loadStorage(signal?: AbortSignal) {
  const [listing, status] = await Promise.allSettled([
    api.json<{ items: Folder[] }>('/assets/folders', { signal }),
    api.json<Storage>('/assets/storage-status', { signal }),
  ])
  if (signal?.aborted) return
  if (listing.status === 'fulfilled') folders.value = listing.value.items
  storage.value = status.status === 'fulfilled' ? status.value : undefined
  storageFailed.value = status.status === 'rejected'
}

function openFolder() {
  folderName.value = ''
  folderError.value = ''
  folderOpen.value = true
}
async function createFolder() {
  assetPending.value = true
  folderError.value = ''
  const path = (folderPath.value === '/' ? '' : folderPath.value) + '/' + folderName.value.trim()
  try {
    const created = await api.json<Folder>('/assets/folders', { method: 'POST', body: { folderPath: path } })
    folderOpen.value = false
    await loadStorage()
    selectFolder(created.folderPath)
  } catch (error) { folderError.value = r1Error(error, t) }
  finally { assetPending.value = false }
}

function editAsset(file: AssetRow) {
  assetError.value = ''
  assetEdit.value = { file, filename: assetLabel(file), folderPath: file.folderPath ?? '/', tags: file.tags?.join(', ') ?? '' }
}
function assetParams(file: AssetRow) {
  return { assetId: String(file.assetId), version: String(file.version) }
}
async function saveAsset() {
  if (!assetEdit.value || assetPending.value) return
  assetPending.value = true
  assetError.value = ''
  const { file, filename, folderPath: destination, tags } = assetEdit.value
  try {
    const changed = await api.json<FileMeta>('/assets/{assetId}/versions/{version}', { method: 'PATCH',
      params: assetParams(file), body: { filename, folderPath: destination, tags: tags.split(/[,，]/).map(tag => tag.trim()).filter(Boolean) },
    })
    assetEdit.value = undefined
    selectFolder(changed.folderPath ?? '/')
    selected.value = changed
    await Promise.all([reloadDirectory(), loadStorage()])
    ElMessage.success(t('已保存文件信息', 'File details saved'))
  } catch (error) { assetError.value = r1Error(error, t) }
  finally { assetPending.value = false }
}
async function openRecycle() {
  assetError.value = ''
  if (recycle.value) { recycle.value = false; return }
  recycle.value = true
  assetPending.value = true
  try { recycled.value = await api.json<FileMeta[]>('/assets', { query: { deletedOnly: true } }) }
  catch (error) { assetError.value = r1Error(error, t) }
  finally { assetPending.value = false }
}

async function recycleFile(file: AssetRow, dryRun: boolean) {
  recycleTarget.value = file
  references.value = []
  blocked.value = true
  referenceMessage.value = ''
  assetPending.value = true
  try {
    await api.json('/assets/{assetId}/versions/{version}', { method: 'DELETE', params: assetParams(file),
      query: dryRun ? { dryRun: true } : undefined,
    })
    if (dryRun) {
      referenceMessage.value = t('没有阻止删除的引用，可以移入回收站。', 'No blocking references. This file can be recycled.')
      blocked.value = false
    } else {
      if (selected.value && assetKey(selected.value) === assetKey(file)) selected.value = undefined
      recycleTarget.value = undefined
      await Promise.all([reloadDirectory(), loadStorage()])
      ElMessage.success(t('文件已移入回收站', 'File moved to the recycle bin'))
    }
  } catch (error) {
    references.value = resourceReferences(error)
    const code = error instanceof PlatformError && error.status === 409 ? '409 ' + error.code + ' · ' : ''
    referenceMessage.value = code + r1Error(error, t)
  } finally { assetPending.value = false }
}

async function restoreFile(file: AssetRow) {
  assetPending.value = true
  assetError.value = ''
  try {
    await api.json('/assets/{assetId}/versions/{version}/restore', { method: 'POST', params: assetParams(file) })
    recycled.value = recycled.value.filter(item => assetKey(item) !== assetKey(file))
    await Promise.all([reloadDirectory(), loadStorage()])
    ElMessage.success(t('文件已恢复', 'File restored'))
  } catch (error) { assetError.value = r1Error(error, t) }
  finally { assetPending.value = false }
}
const fileCategory = ref<ProjectFileCategory>('all')
const categoryOptions: Array<{ value: ProjectFileCategory; zh: string; en: string }> = [
  { value: 'all', zh: '全部文件', en: 'All' },
  { value: 'model', zh: '三维模型', en: '3D Models' },
  { value: 'terrain_imagery', zh: '地形影像', en: 'Terrain & Imagery' },
  { value: 'gis_vector', zh: '矢量地理', en: 'GIS & Vector' },
  { value: 'tabular_doc', zh: '表格文档', en: 'Tables & Docs' },
]
const assetRows = computed<AssetRow[]>(() => {
  const base: AssetRow[] = files.value.length
    ? files.value
    : (canBrowse.value && directoryRestricted.value ? (project.setup?.referencedAssets ?? []) : [])
  const inFolder = base.filter(row => String(row.folderPath ?? '/') === String(folderPath.value))
  if (fileCategory.value === 'all') return inFolder
  return inFolder.filter(row => classifyAssetRow(row) === fileCategory.value)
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
function openUpload() {
  uploadOpen.value = true
}

async function reloadDirectory(signal?: AbortSignal) {
  directoryPending.value = auth.session?.role === 'project_admin'
  objectsState.value = 'loading'
  const canReadObjects = !!auth.session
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
  uploadOpen.value = false
  folderPath.value = '/'
  folders.value = []
  storage.value = undefined
  recycle.value = false
  recycled.value = []
  datasetCache.clear()
  directoryPending.value = false
  reset()
  if (!session) return
  await Promise.all([reloadDirectory(controller.signal), loadStorage(controller.signal)])
}, { immediate: true })

function assetKey(asset: Pick<AssetRow, 'assetId' | 'version'>) {
  return JSON.stringify([String(asset.assetId), String(asset.version)])
}

async function addFile(meta: FileMeta) {
  files.value = [meta, ...files.value.filter(file => assetKey(file) !== assetKey(meta))]
  if (folderPath.value !== '/' && String(meta.assetId) !== 'PROJECT-SETUP') {
    try {
      const moved = await api.json<FileMeta>('/assets/{assetId}/versions/{version}', { method: 'PATCH',
        params: assetParams(meta), body: { folderPath: folderPath.value },
      })
      files.value = [moved, ...files.value.filter(file => assetKey(file) !== assetKey(moved))]
    } catch (error) {
      selectFolder('/')
      ElMessage.warning(r1Error(error, t))
    }
  }
  await loadStorage()
  if (String(meta.assetId) === 'PROJECT-SETUP') await project.reloadSetup()
}

</script>

<template>
  <article class="case-page asset-workspace" data-testid="p06-page">
    <Teleport defer to="#is3-page-actions">
      <ElButton type="primary" size="small" :disabled="!canUpload" data-testid="p06-upload-open" @click="openUpload">
        {{ t('+ 上传项目文件', '+ Upload project file') }}
      </ElButton>
      <ElDropdown v-if="canUpload" trigger="click" @command="(cmd: string) => { if (cmd === 'bundle') bundleOpen = true }">
        <ElButton size="small" data-testid="p06-more-actions">
          {{ t('更多操作', 'More') }}
        </ElButton>
        <template #dropdown>
          <ElDropdownMenu>
            <ElDropdownItem command="bundle" data-testid="p06-bundle-open">
              {{ t('导入示例数据包 (ZIP)', 'Import sample bundle (ZIP)') }}
            </ElDropdownItem>
          </ElDropdownMenu>
        </template>
      </ElDropdown>
      <ElButton size="small" :type="mode === 'assets' ? 'primary' : 'default'" data-testid="p06-assets" :aria-pressed="mode === 'assets'" @click="setMode('assets')">{{ t('项目文件库', 'Project files') }}</ElButton>
      <ElButton size="small" :type="mode === 'objects' ? 'primary' : 'default'" data-testid="p06-objects" :aria-pressed="mode === 'objects'" @click="setMode('objects')">{{ t('对象数据', 'Object data') }}</ElButton>
      <ElButton size="small" :type="mode === 'business' ? 'primary' : 'default'" data-testid="p06-business" :aria-pressed="mode === 'business'" @click="setMode('business')">{{ t('业务数据', 'Business data') }}</ElButton>
    </Teleport>
    <RoleActionGuard v-if="mode === 'assets'"
      :required-roles="['project_admin']"
      action-label-zh="上传并登记受控文件资产"
      action-label-en="uploading controlled assets"
    />
    <div v-if="mode === 'assets'" class="case-row asset-navigation">
      <div class="case-row">
        <ElTag v-if="storage" :type="storage.healthy ? 'success' : 'danger'" effect="plain" data-testid="p06-storage">
          {{ storage.backend === 's3' ? 'SeaweedFS / S3 · ' + storage.bucket : t('本地存储', 'Local storage') }} ·
          {{ storage.healthy ? t('正常', 'Healthy') : t('不可用', 'Unavailable') }}
        </ElTag>
        <ElTag v-else-if="storageFailed" type="warning" data-testid="p06-storage">{{ t('存储状态不可用', 'Storage status unavailable') }}</ElTag>
        <span v-if="storage" class="case-caption">{{ t('S3 对象', 'S3 objects') }} {{ storage.s3ObjectCount }} ·
          {{ t('历史本地文件', 'Legacy local files') }} {{ storage.legacyLocalCount }}</span>
      </div>
      <div class="case-row">
        <ElButton v-if="canCreateFolder && !recycle" size="small" data-testid="p06-folder-create" @click="openFolder">{{ t('+ 新建文件夹', '+ New folder') }}</ElButton>
        <ElButton v-if="canUpload" size="small" :type="recycle ? 'primary' : 'default'" data-testid="p06-recycle" @click="openRecycle">
          {{ recycle ? t('返回文件库', 'Back to files') : t('回收站', 'Recycle bin') }}
        </ElButton>
      </div>
    </div>
    <ElAlert v-if="assetError && !assetEdit" type="error" :title="assetError" :closable="false" />
    <div v-if="mode === 'assets' && !recycle" class="case-split">
      <section class="is3-panel case-panel">
        <div class="case-row" style="justify-content: space-between; margin-bottom: 8px; flex-wrap: wrap; gap: 6px;">
          <h2 style="margin: 0;">{{ t('项目文件目录', 'Project files') }}</h2>
          <div class="case-row" style="gap: 4px;" data-testid="p06-category-tabs">
            <ElButton
              v-for="cat in categoryOptions"
              :key="cat.value"
              size="small"
              :type="fileCategory === cat.value ? 'primary' : 'default'"
              plain
              :data-testid="`p06-cat-${cat.value}`"
              @click="fileCategory = cat.value"
            >
              {{ t(cat.zh, cat.en) }}
            </ElButton>
          </div>
        </div>
        <div v-if="folderTree.length" class="case-row asset-folder-nav">
          <ElTreeSelect :model-value="folderPath" :data="folderTree" node-key="folderPath" check-strictly
            :props="{ label: 'displayName', value: 'folderPath' }" :aria-label="t('虚拟目录', 'Virtual folders')"
            data-testid="p06-folder-tree" @change="selectFolder">
            <template #default="{ data }">{{ data.displayName }} <small>({{ data.fileCount }})</small></template>
          </ElTreeSelect>
          <ElBreadcrumb separator="/">
            <ElBreadcrumbItem><ElButton link @click="selectFolder('/')">{{ t('根目录', 'Root') }}</ElButton></ElBreadcrumbItem>
            <ElBreadcrumbItem v-for="crumb in breadcrumbs" :key="crumb.path"><ElButton link @click="selectFolder(crumb.path)">{{ crumb.name }}</ElButton></ElBreadcrumbItem>
          </ElBreadcrumb>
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
                  :aria-pressed="String(selected?.assetId) === String(row.assetId) && String(selected?.version) === String(row.version)"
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
        <div v-if="selected && canUpload" class="case-row asset-lifecycle-actions">
          <ElButton size="small" data-testid="p06-edit-file" @click="editAsset(selected)">{{ t('移动目录 / 重命名', 'Move / rename') }}</ElButton>
          <ElButton size="small" type="danger" plain :disabled="assetPending" data-testid="p06-recycle-file"
            @click="recycleFile(selected, true)">{{ t('移入回收站', 'Move to recycle bin') }}</ElButton>
        </div>
        <TypedAssetPreview v-if="selected" :key="assetKey(selected)" :file="selected" />
        <p v-else class="case-caption">{{ t('选择资产以预览内容。', 'Select an asset to preview its contents.') }}</p>
      </section>
    </div>
    <ElCard v-else-if="mode === 'assets' && recycle" shadow="never" data-testid="p06-recycle-list">
      <template #header><h2>{{ t('工程文件回收站', 'Project recycle bin') }}</h2></template>
      <ElTable v-loading="assetPending" :data="recycled" :row-key="assetKey" size="small"
        :empty-text="t('回收站为空。', 'The recycle bin is empty.')">
        <ElTableColumn :label="t('文件名称', 'File name')" min-width="150">
          <template #default="{ row }">{{ assetLabel(row) }} · {{ row.assetId }}</template>
        </ElTableColumn>
        <ElTableColumn prop="version" :label="t('版本', 'Version')" min-width="85" />
        <ElTableColumn prop="folderPath" :label="t('原目录', 'Original folder')" min-width="105" />
        <ElTableColumn :label="t('操作', 'Actions')" min-width="90">
          <template #default="{ row }"><ElButton type="primary" link :disabled="assetPending"
            :data-testid="'p06-restore-' + String(row.assetId)" @click="restoreFile(row)">{{ t('恢复文件', 'Restore file') }}</ElButton></template>
        </ElTableColumn>
      </ElTable>
    </ElCard>
    <BusinessDataPanel v-else-if="mode === 'business'" :key="auth.sessionContext" :objects="objects" />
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
    <ReferenceBlockDialog :model-value="!!recycleTarget" :title="t('移入回收站 · 引用预检', 'Recycle file · Reference check')"
      :message="referenceMessage" :label="recycleTarget ? assetLabel(recycleTarget) : ''" :references="references"
      :pending="assetPending" :blocked="blocked" :action="t('移入回收站', 'Move to recycle bin')"
      @update:model-value="(open: boolean) => { if (!open) recycleTarget = undefined }"
      @confirm="recycleTarget && recycleFile(recycleTarget, false)" />
    <ElDialog v-model="folderOpen" :title="t('新建文件夹', 'New folder')" width="min(420px, 94vw)">
      <ElAlert v-if="folderError" type="error" :title="folderError" :closable="false" />
      <ElForm label-position="top" @submit.prevent="createFolder">
        <ElFormItem :label="t('上级目录', 'Parent folder')"><code>{{ folderPath }}</code></ElFormItem>
        <ElFormItem required :label="t('文件夹名称', 'Folder name')"><ElInput v-model.trim="folderName" data-testid="p06-folder-name" /></ElFormItem>
      </ElForm>
      <template #footer><ElButton @click="folderOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :disabled="!folderName || folderName.includes('/')" :loading="assetPending"
          data-testid="p06-folder-save" @click="createFolder">{{ t('新建文件夹', 'Create folder') }}</ElButton></template>
    </ElDialog>
    <ElDialog :model-value="!!assetEdit" :title="t('移动目录 / 重命名', 'Move / rename')" width="min(470px, 94vw)"
      @update:model-value="(open: boolean) => { if (!open) assetEdit = undefined }">
      <ElAlert v-if="assetError" type="error" :title="assetError" :closable="false" />
      <ElForm v-if="assetEdit" label-position="top" @submit.prevent="saveAsset">
        <ElFormItem :label="t('文件显示名称', 'File display name')" required>
          <ElInput v-model.trim="assetEdit.filename" data-testid="p06-file-name" />
        </ElFormItem>
        <ElFormItem :label="t('目标目录', 'Destination folder')" required>
          <ElSelect v-model="assetEdit.folderPath" filterable data-testid="p06-file-folder">
            <ElOption v-for="folder in folders" :key="String(folder.folderPath)" :value="String(folder.folderPath)" :label="folder.folderPath" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('标签（以逗号分隔）', 'Tags (comma separated)')"><ElInput v-model.trim="assetEdit.tags" /></ElFormItem>
      </ElForm>
      <template #footer><ElButton @click="assetEdit = undefined">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :disabled="!assetEdit?.filename" :loading="assetPending"
          data-testid="p06-file-save" @click="saveAsset">{{ t('保存', 'Save') }}</ElButton></template>
    </ElDialog>
    <UnifiedProjectFileDrawer
      v-model="uploadOpen"
      :allowed="canUpload"
      :existing-files="files"
      @registered="addFile"
    />
  </article>
</template>

<style scoped>
.asset-navigation { justify-content: space-between; flex-wrap: wrap; gap: 8px; }
.asset-folder-nav { margin-bottom: 8px; flex-wrap: wrap; }
.asset-folder-nav .el-tree-select { max-width: min(215px, 100%); }
.asset-lifecycle-actions { margin-bottom: 8px; flex-wrap: wrap; }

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
