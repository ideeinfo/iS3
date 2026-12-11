<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, onMounted, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import { r1Error, resourceReferences, type ResourceReference } from '../../api/r1Errors'
import ReferenceBlockDialog from '../../components/common/ReferenceBlockDialog.vue'
import type { components, operations } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { useClientList } from '../../workbench/useClientList'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import DataTemplateBar from '../../components/DataTemplateBar.vue'
import DictionaryValueFields from '../../components/data/DictionaryValueFields.vue'
import { objectTree } from '../projects/projectCatalog'
import {
  csvSource, defaultFieldMap, editRows, encodeSource, inferMap, isMonitorPoint, registryCommandKey, registryKinds,
  canonicalRegistryKind, type EditableRow, type RegistryFieldMap, type RegistryObject, type RegistrySourceRow, type RegistryTemplate,
} from './registrySource'
import { workbookSource } from './registryWorkbook'

type ListedObject = components['schemas']['ListedObject']
type Dictionary = components['schemas']['MetaDictionary']
type Attributes = components['schemas']['R2ObjectAttributes']
type AttributeScalar = string | number | boolean | null
type FacilityZoneProfile = components['schemas']['FacilityZoneProfile']
type BoundarySource = NonNullable<FacilityZoneProfile['boundarySource']>
type ZoneDraft = {
  crs: string
  verticalDatum: string
  boundarySource: BoundarySource
  sourceAssetId: string
  sourceAssetVersion: string
  sourceFeatureId: string
  areaM2: string
  geometryText: string
  expectedRevision: number
}
type Preview = components['schemas']['Preview']
type PreviewItem = Preview['items'][number]
type CommitBody = operations['commitImport']['requestBody']['content']['application/json']
type CommitResult = operations['commitImport']['responses'][201]['content']['application/json']
type Submission = { previewId: string; key: string; body: CommitBody }
type Job = 'file' | 'preview' | 'commit' | 'template' | 'direct' | null
type Message = [zh: string, en: string]

const { api, auth, project, locale, t, bearer } = useWorkbench()

// 主界面：已入库工程对象台账管理状态
const catalog = ref<ListedObject[]>([])
const zoneProfiles = ref<Record<string, FacilityZoneProfile>>({})
const catalogLoading = ref(false)
const catalogReady = ref(false)
const catalogFailure = ref<Message>()
const selectedTreeId = ref('')
const catalogKindFilter = ref('all')

// 弹窗开关：批量导入弹窗 + 主界面单条新增/编辑弹窗 + 草稿行弹窗
const batchImportOpen = ref(false)
const directEditor = ref<{ row: EditableRow; isEdit: boolean; zone: ZoneDraft; description: string }>()
const directError = ref<Message>()
const dictionaries = ref<Dictionary[]>([])
const attributeKey = ref('')
const attributeValues = ref<Record<string, AttributeScalar>>({})
const attributesDirty = ref(false)
const attributesLoading = ref(false)
const attributesUnavailable = ref(false)
const dictionaryKey = (code: string, version: string) => JSON.stringify([String(code), String(version)])
const attributeDictionary = computed(() => dictionaries.value.find(dictionary =>
  dictionaryKey(dictionary.dictCode, dictionary.version) === attributeKey.value))

watch(directEditor, async (editor, _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  attributeKey.value = ''
  attributeValues.value = {}
  dictionaries.value = []
  attributesDirty.value = false
  attributesUnavailable.value = false
  attributesLoading.value = Boolean(editor)
  if (!editor) return
  try {
    const [published, attached] = await Promise.all([
      api.json<Dictionary[]>('/dictionaries', { signal: controller.signal }),
      editor.isEdit
        ? api.json<Attributes | undefined>('/objects/{objectId}/attributes', {
            params: { objectId: String(editor.row.objectId) }, signal: controller.signal,
          })
        : Promise.resolve(undefined),
    ])
    if (controller.signal.aborted) return
    dictionaries.value = published.filter(dictionary => dictionary.kind === 'general')
    if (attached) {
      attributeKey.value = dictionaryKey(attached.dictCode, attached.dictVersion)
      attributeValues.value = attached.values as Record<string, AttributeScalar>
    }
  } catch {
    if (!controller.signal.aborted) attributesUnavailable.value = true
  } finally {
    if (!controller.signal.aborted) attributesLoading.value = false
  }
})

function selectAttributeDictionary(value: string) {
  attributeKey.value = value || ''
  attributeValues.value = {}
  attributesDirty.value = true
}

function setAttributeValues(values: Record<string, AttributeScalar>) {
  attributeValues.value = values
  attributesDirty.value = true
}
const replayZonesCache = ref<{ assetId: string; version: string; crs: string; verticalDatum: string; zones: { id: string; zh: string; en: string; areaM2: number; ring: [number, number][] }[] }>()
const loadingReplayZones = ref(false)

// 批量导入弹窗内部状态
const sourceRows = ref<RegistrySourceRow[]>([])
const sourceName = ref('')
const rows = ref<EditableRow[]>([])
const sourceBaseline = ref<EditableRow[]>([])
const editing = ref<{ row: EditableRow; fromCatalog: boolean }>()
const removing = ref<EditableRow>()
const preview = ref<Preview>()
const selection = ref(new Set<number>())
const effectiveAt = ref('')
const busy = ref<Job>(null)
const failure = ref<Message>()
const notice = ref<Message>()
const templateVersion = ref('')
const fieldMap = ref<RegistryFieldMap>({ ...defaultFieldMap })
const defaultParent = ref('')
const importSample = computed(() => project.setup?.registry?.importSample)
const templateId = ref('')
const savedTemplate = ref<{ templateId: string; version: string }>()
const registeredTemplates = computed(() => {
  const rows = project.setupState?.registryTemplates ?? []
  const saved = savedTemplate.value
  return saved && !rows.some(row => row.templateId === saved.templateId && row.version === saved.version)
    ? [...rows, saved] : rows
})
const templateIds = computed(() => [...new Set(registeredTemplates.value.map(item => item.templateId))])
const templateVersions = computed(() => registeredTemplates.value.filter(row => row.templateId === templateId.value).map(row => row.version))
function chooseTemplate(id: string) {
  templateId.value = id
  const configured = project.setup?.registry
  templateVersion.value = (configured?.templateId === id ? configured.templateVersion : undefined)
    || (templateVersions.value.length === 1 ? templateVersions.value[0] : '')
  clearTemplate()
}
const template = ref<RegistryTemplate>()
const useTemplate = ref(false)
const lastSubmission = ref<Submission>()
const committed = ref<CommitResult>()
const intentKeys = new Map<string, string>()

const canEdit = computed(() => auth.session?.role === 'project_admin')
const trialPoints = computed(() => [...new Set(project.setup?.iot?.trial?.bindings.map(item => item.pointId) ?? [])])
const missingTrialPoints = computed(() => {
  const registeredPoints = new Set(catalog.value.filter(isMonitorPoint).map(item => String(item.objectId)))
  return trialPoints.value.filter(point => !registeredPoints.has(point))
})
const mappingFields: Array<{ key: keyof RegistryFieldMap; zh: string; en: string }> = [
  { key: 'objectId', zh: '对象编号', en: 'Object ID' },
  { key: 'parentId', zh: '上级编号', en: 'Parent ID' },
  { key: 'kind', zh: '对象类别', en: 'Object type' },
  { key: 'name', zh: '名称', en: 'Name' },
]

// 工程对象层级树与子树过滤
const treeItems = computed(() => objectTree(catalog.value))
const treeProps = { label: 'name', children: 'children' }
const rootParentId = computed(() => {
  const roots = catalog.value.filter(item => !item.parentId)
  return roots.length === 1 ? String(roots[0].objectId) : ''
})

const subtreeIds = computed<Set<string> | null>(() => {
  if (!selectedTreeId.value) return null
  const ids = new Set<string>([selectedTreeId.value])
  let changed = true
  while (changed) {
    changed = false
    for (const item of catalog.value) {
      const id = String(item.objectId)
      const parent = item.parentId ? String(item.parentId) : ''
      if (parent && ids.has(parent) && !ids.has(id)) {
        ids.add(id)
        changed = true
      }
    }
  }
  return ids
})

const filteredCatalog = computed(() => {
  const scope = subtreeIds.value
  return catalog.value.filter(item => {
    const id = String(item.objectId)
    const matchTree = !scope || scope.has(id)
    const matchKind = catalogKindFilter.value === 'all' || canonicalRegistryKind(item.kind) === catalogKindFilter.value
    return matchTree && matchKind
  })
})

const catalogList = useClientList(filteredCatalog, {
  text: item => [item.objectId, item.name, item.parentId ?? '', typeName(item.kind)],
  sortFields: {
    objectId: item => String(item.objectId),
    name: item => item.name,
    kind: item => typeName(item.kind),
    parentId: item => String(item.parentId ?? ''),
  },
})
const {
  query: catalogQuery,
  page: catalogPage,
  pageSize: catalogPageSize,
  total: catalogTotal,
  items: pagedCatalog,
} = catalogList

watch([selectedTreeId, catalogKindFilter], () => {
  catalogPage.value = 1
})

const selectedObject = computed(() => catalog.value.find(item => String(item.objectId) === selectedTreeId.value))
const editableObject = computed(() => selectedObject.value && isEditableCatalogItem(selectedObject.value) ? selectedObject.value : undefined)

function isEditableCatalogItem(item: ListedObject) {
  return registryKinds.some(kind => kind === item.kind)
}

// 批量导入内部计算属性
const rowStatuses = computed(() => new Map(preview.value?.items.map(item => [item.rowNo, item])))
const readyRows = computed(() => rows.value.filter(row => isReady(rowStatuses.value.get(row.rowNo))))
const problems = computed(() => preview.value?.items.filter(item => !isReady(item)).length ?? 0)
const conflictRows = computed(() => {
  const conflicts = new Set<number>()
  const seen = new Set<string>()
  for (const row of rows.value) {
    const key = row.objectId.trim()
    if (rowStatuses.value.get(row.rowNo)?.status === 'conflict') {
      if (seen.has(key)) conflicts.add(row.rowNo)
      seen.add(key)
    }
  }
  return conflicts
})

const parentOptions = computed(() => {
  const excluded = (editing.value?.row.objectId ?? directEditor.value?.row.objectId ?? '').trim()
  const options = new Map<string, string>()
  for (const item of catalog.value) options.set(String(item.objectId), item.name)
  for (const row of rows.value) {
    const id = row.objectId.trim()
    if (id && !options.has(id)) options.set(id, row.name)
  }
  return Array.from(options, ([id, name]) => ({ id, name })).filter(option => option.id !== excluded)
})

const editorValid = computed(() => {
  const row = editing.value?.row
  return Boolean(row?.objectId.trim() && row.name.trim() && row.parentId.trim()
    && row.parentId.trim() !== row.objectId.trim() && row.kind)
})

const directValid = computed(() => {
  const row = directEditor.value?.row
  return Boolean(row?.name.trim() && row.kind)
})

const uploadInput = ref<HTMLInputElement>()
const onlyProblems = ref(false)
const shownRows = computed(() => onlyProblems.value && preview.value
  ? rows.value.filter(row => !isReady(rowStatuses.value.get(row.rowNo))) : rows.value)
const registryList = useClientList(shownRows, {
  text: row => [row.rowNo, row.objectId, row.parentId, row.name, typeName(row.kind), statusName(rowStatuses.value.get(row.rowNo))],
  sortFields: {
    rowNo: row => row.rowNo,
    objectId: row => row.objectId,
    parentId: row => row.parentId,
    kind: row => typeName(row.kind),
    name: row => row.name,
  },
})
const { query: registryQuery, page: registryPage, pageSize: registryPageSize, total: registryTotal, items: pagedRows } = registryList
watch(onlyProblems, () => { registryPage.value = 1 })

function isReady(item?: PreviewItem) {
  return item?.status === 'ready' || item?.status === 'unchanged'
}

function typeName(kind: string) {
  switch (canonicalRegistryKind(kind)) {
    case 'area': return t('片区', 'Area')
    case 'facility': return t('设施', 'Facility')
    case 'zone': return t('设施分区', 'Facility zone')
    case 'entrance': return t('入口', 'Entrance')
    case 'point': return t('测点', 'Monitor')
    case 'component': return t('构件', 'Component')
    case 'span': return t('梁段', 'Span')
    default: return kind
  }
}

function boundarySourceLabel(source?: string) {
  switch (source) {
    case 'simulation': return t('模拟划分', 'Simulation boundary')
    case 'survey': return t('测绘边界', 'Surveyed boundary')
    case 'model_feature': return t('模型要素', 'Model feature')
    case 'manual': return t('人工绘制', 'Manual boundary')
    default: return t('待补范围', 'Boundary pending')
  }
}

function kindTagType(kind: string): 'primary' | 'success' | 'info' | 'warning' {
  if (isMonitorPoint({ kind })) return 'success'
  if (kind === 'area') return 'info'
  if (kind === 'zone') return 'warning'
  if (kind === 'entrance') return 'warning'
  return 'primary'
}

function statusName(item?: PreviewItem) {
  switch (item?.status) {
    case 'ready': return t('可提交', 'Ready')
    case 'unchanged': return t('无变更', 'Unchanged')
    case 'conflict': return t('重复或冲突', 'Duplicate or conflict')
    case 'missingParent': return t('缺上级', 'Missing parent')
    case 'blocked': return t('上级需处理', 'Parent needs review')
    default: return t('待预览', 'Not checked')
  }
}

function statusDetail(item?: PreviewItem) {
  if (!item?.reason) return ''
  switch (item.status) {
    case 'missingParent': return t(`未找到上级 ${item.reason}`, `Parent ${item.reason} was not found`)
    case 'blocked': return t(`先处理上级 ${item.reason}`, `Review parent ${item.reason} first`)
    case 'conflict': return t('请核对对象编号、归属或字段值', 'Check the object ID, parent or field values')
    case 'unchanged': return t('值与已有条目相同', 'Matches an existing row')
    default: return ''
  }
}

function feedback(error: unknown): Message {
  if (error instanceof PlatformError) {
    if (error.status === 401) return ['请先连接有效的项目会话。', 'Connect a valid project session first.']
    if (error.status === 403) return ['当前会话无权执行此操作。', 'Your current session cannot perform this action.']
    if (error.status === 404) return ['未找到指定模板或预览。', 'The template or preview was not found.']
    if (error.status === 409) return ['预览或版本已变更，请核对后重新操作。', 'The preview or version changed. Review it and try again.']
    if (error.status === 422) return [`请核对输入：${error.message}`, 'Check the input and resolve any rows that need review.']
    return ['平台暂未完成请求，可重试。', 'The platform could not complete the request. Try again.']
  }
  return ['未能完成操作，请稍后再试。', 'The operation could not be completed. Try again.']
}

function clearPreview() {
  preview.value = undefined
  selection.value = new Set()
  committed.value = undefined
  lastSubmission.value = undefined
  failure.value = undefined
  notice.value = undefined
}

function setSource(source: RegistrySourceRow[], name: string, map = inferMap(source[0])) {
  sourceRows.value = source
  sourceName.value = name
  fieldMap.value = map
  template.value = undefined
  useTemplate.value = false
  defaultParent.value = ''
  sourceBaseline.value = editRows(source, map)
  rows.value = sourceBaseline.value.map(row => ({ ...row }))
  clearPreview()
}

async function loadSample() {
  const asset = importSample.value
  if (!asset || busy.value || !canEdit.value) return
  const session = bearer.value
  busy.value = 'file'
  try {
    const response = await api.readFile(asset)
    const source = csvSource(await response.text())
    if (session === bearer.value) setSource(source, `${asset.assetId} · ${asset.version}`)
  } catch {
    if (session === bearer.value) failure.value = ['无法读取当前工程的台账样例。', 'Could not read the registry sample for this project.']
  } finally {
    if (session === bearer.value) busy.value = null
  }
}

async function receiveFile(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || busy.value || !canEdit.value) return
  failure.value = undefined
  if (file.size > 4 * 1024 * 1024) {
    failure.value = ['请选择不大于 4 MB 的文件。', 'Choose a file no larger than 4 MB.']
    return
  }
  busy.value = 'file'
  const session = bearer.value
  try {
    const extension = file.name.toLowerCase().slice(file.name.lastIndexOf('.'))
    if (extension !== '.csv' && extension !== '.xlsx') throw new Error('REGISTRY_FORMAT')
    const source = extension === '.xlsx' ? workbookSource(new Uint8Array(await file.arrayBuffer())) : csvSource(await file.text())
    if (session === bearer.value) setSource(source, file.name)
  } catch {
    if (session === bearer.value) failure.value = ['无法识别台账。请检查 CSV 编码和列数，或使用含五行属性表头的 XLSX。',
      'Could not read the registry. Check the CSV encoding and columns, or use an XLSX file with five metadata rows.']
  } finally {
    if (session === bearer.value) busy.value = null
  }
}

function nextRowNumber() {
  const source = sourceBaseline.value.reduce((top, row) => Math.max(top, row.rowNo), 1)
  return rows.value.reduce((top, row) => Math.max(top, row.rowNo), source) + 1
}

function emptyZoneDraft(profile?: FacilityZoneProfile): ZoneDraft {
  return {
    crs: profile?.crs ?? 'facility-local-ENU',
    verticalDatum: profile?.verticalDatum ?? (project.setup?.profile?.surveyedFacility?.anchor?.verticalDatum || ''),
    boundarySource: profile?.boundarySource ?? 'simulation',
    sourceAssetId: profile?.sourceAsset?.assetId ?? '',
    sourceAssetVersion: profile?.sourceAsset?.version ?? '',
    sourceFeatureId: profile?.sourceFeatureId ?? '',
    areaM2: profile?.areaM2 != null ? String(profile.areaM2) : '',
    geometryText: profile?.geometry ? JSON.stringify(profile.geometry) : '',
    expectedRevision: profile?.revision ?? 0,
  }
}

async function loadZoneProfilesIfNeeded(items: ListedObject[], session: string) {
  if (!items.some(item => item.kind === 'zone')) {
    zoneProfiles.value = {}
    return
  }
  try {
    const profiles = await api.json<FacilityZoneProfile[]>('/objects/zones')
    if (session !== bearer.value) return
    zoneProfiles.value = Object.fromEntries(profiles.map(p => [String(p.objectId), p]))
  } catch {
    // 静默降级：仅影响空间元数据展示，不阻塞台账主列表
  }
}

async function importReplayZoneBoundary(sourceZoneId?: string) {
  const sf = project.setup?.profile?.surveyedFacility
  if (!sf?.replay || !directEditor.value) return
  loadingReplayZones.value = true
  try {
    let cache = replayZonesCache.value
    if (!cache || cache.assetId !== sf.replay.assetId || cache.version !== sf.replay.version) {
      const resp = await api.readFile(sf.replay)
      const data = await resp.json() as {
        coordinateSystem: string; verticalDatum: string
        zones: { id: string; zh: string; en: string; areaM2: number; ring: [number, number][] }[]
      }
      cache = {
        assetId: sf.replay.assetId, version: sf.replay.version,
        crs: data.coordinateSystem || 'facility-local-ENU',
        verticalDatum: data.verticalDatum || sf.anchor?.verticalDatum || '',
        zones: data.zones ?? [],
      }
      replayZonesCache.value = cache
    }
    const targetId = sourceZoneId || directEditor.value.zone.sourceFeatureId.trim() || cache.zones[0]?.id
    const picked = cache.zones.find(z => z.id === targetId) ?? cache.zones[0]
    if (!picked) return
    directEditor.value.zone = {
      ...directEditor.value.zone,
      crs: cache.crs,
      verticalDatum: cache.verticalDatum,
      boundarySource: 'simulation',
      sourceAssetId: cache.assetId,
      sourceAssetVersion: cache.version,
      sourceFeatureId: picked.id,
      areaM2: String(picked.areaM2),
      geometryText: JSON.stringify({ type: 'Polygon', ring: picked.ring }),
    }
    if (!directEditor.value.row.name.trim()) {
      directEditor.value.row.name = `${sf.id} ${picked.zh}分区`
    }
    if (!directEditor.value.row.objectId.trim()) {
      directEditor.value.row.objectId = `${sf.id}-ZONE-${picked.id}`
    }
    if (!directEditor.value.row.parentId.trim()) {
      directEditor.value.row.parentId = sf.id
    }
  } catch {
    directError.value = ['读取模拟资产分区边界失败，请确认资产已登记。', 'Failed to read simulation zone boundary.']
  } finally {
    loadingReplayZones.value = false
  }
}

// 主界面：单条新增 / 编辑对象（直接一步入库）
function openDirectCreate() {
  if (!canEdit.value || busy.value) return
  directError.value = undefined
  directEditor.value = {
    row: {
      rowNo: 2,
      objectId: '',
      name: '',
      parentId: selectedObject.value ? String(selectedObject.value.objectId) : rootParentId.value,
      kind: 'point',
    },
    isEdit: false,
    description: '',
    zone: emptyZoneDraft(),
  }
}

function openDirectEdit(item: ListedObject) {
  if (!canEdit.value || busy.value || !isEditableCatalogItem(item)) return
  directError.value = undefined
  directEditor.value = {
    row: {
      rowNo: 2,
      objectId: String(item.objectId),
      name: item.name,
      parentId: String(item.parentId ?? ''),
      kind: item.kind as EditableRow['kind'],
    },
    isEdit: true,
    description: item.description ?? '',
    zone: emptyZoneDraft(zoneProfiles.value[String(item.objectId)]),
  }
}

async function saveDirectObject() {
  if (!canEdit.value || !directValid.value || !directEditor.value || busy.value) return
  directError.value = undefined
  busy.value = 'direct'
  const session = bearer.value
  const { objectId, parentId, kind, name } = directEditor.value.row
  const zoneDraft = directEditor.value.zone
  let parsedGeometry: Record<string, unknown> | undefined
  if (kind === 'zone' && zoneDraft.geometryText.trim()) {
    try {
      const value = JSON.parse(zoneDraft.geometryText)
      if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('bad')
      parsedGeometry = value as Record<string, unknown>
    } catch {
      directError.value = ['分区空间范围 JSON 格式无效，请核对后重试。', 'Invalid zone boundary JSON.']
      busy.value = null
      return
    }
  }
  const editor = directEditor.value
  const dictionary = attributeDictionary.value
  const body = { name: name.trim(), kind, parentId: parentId?.trim() || null, description: editor.description.trim() || null,
    ...(attributesDirty.value ? {
      attributes: dictionary ? { dictCode: dictionary.dictCode, dictVersion: dictionary.version, values: attributeValues.value } : null,
    } : {}),
  }
  const headers = { 'X-Project-Id': String(project.currentProjectId) }
  try {
    const stored = editor.isEdit
      ? await api.json<ListedObject>('/objects/{objectId}', { method: 'PUT', params: { objectId: String(objectId) }, headers, body })
      : await api.json<ListedObject>('/objects', { method: 'POST', headers, body: { ...body, objectId: objectId.trim() || undefined } })
    if (session !== bearer.value) return
    editor.isEdit = true
    editor.row.objectId = String(stored.objectId)
    if (kind === 'zone' && parsedGeometry) {
      const areaNum = zoneDraft.areaM2.trim() ? Number(zoneDraft.areaM2) : undefined
      await api.json<FacilityZoneProfile>('/objects/zones/{objectId}', {
        method: 'PUT',
        params: { objectId: String(stored.objectId) },
        body: {
          crs: zoneDraft.crs.trim() || 'facility-local-ENU',
          ...(zoneDraft.verticalDatum.trim() ? { verticalDatum: zoneDraft.verticalDatum.trim() } : {}),
          boundarySource: zoneDraft.boundarySource,
          ...(zoneDraft.sourceAssetId.trim() && zoneDraft.sourceAssetVersion.trim()
            ? { sourceAsset: { assetId: zoneDraft.sourceAssetId.trim(), version: zoneDraft.sourceAssetVersion.trim() } } : {}),
          ...(zoneDraft.sourceFeatureId.trim() ? { sourceFeatureId: zoneDraft.sourceFeatureId.trim() } : {}),
          ...(areaNum !== undefined && Number.isFinite(areaNum) && areaNum >= 0 ? { areaM2: areaNum } : {}),
          geometry: parsedGeometry,
          expectedRevision: zoneDraft.expectedRevision,
        },
      })
      if (session !== bearer.value) return
    }
    directEditor.value = undefined
    await reloadCatalog()
    ElMessage.success(t(`工程对象 ${stored.objectId} 已保存入库`, `Object ${stored.objectId} saved`))
  } catch (error) {
    if (session === bearer.value) directError.value = [r1Error(error, zh => zh), r1Error(error, (_, en) => en)]
  } finally {
    busy.value = null
  }
}

const archiveTarget = ref<ListedObject>()
const referenceRows = ref<ResourceReference[]>([])
const archiveCheck = ref('')
const archiveBlocked = ref(false)
const lifecyclePending = ref(false)
const archivedOpen = ref(false)
const archivedRows = ref<ListedObject[]>([])
const archivedError = ref('')

async function requestArchive(row: ListedObject, dryRun: boolean) {
  if (lifecyclePending.value) return
  archiveTarget.value = row
  referenceRows.value = []
  archiveCheck.value = ''
  archiveBlocked.value = true
  lifecyclePending.value = true
  try {
    await api.json('/objects/{objectId}', { method: 'DELETE', params: { objectId: String(row.objectId) },
      query: dryRun ? { dryRun: true } : undefined,
    })
    if (dryRun) {
      archiveCheck.value = t('引用检查通过，可以安全停用。', 'No blocking references. This object can be deactivated.')
      archiveBlocked.value = false
    } else {
      archiveTarget.value = undefined
      if (String(row.objectId) === selectedTreeId.value) selectedTreeId.value = ''
      await reloadCatalog()
      ElMessage.success(t('工程对象已停用', 'Object deactivated'))
    }
  } catch (error) {
    referenceRows.value = resourceReferences(error)
    const code = error instanceof PlatformError && error.status === 409 ? '409 ' + error.code + ' · ' : ''
    archiveCheck.value = code + r1Error(error, t)
  } finally { lifecyclePending.value = false }
}

async function readArchived() {
  archivedOpen.value = true
  archivedError.value = ''
  lifecyclePending.value = true
  try {
    const all = await api.json<ListedObject[]>('/objects', { query: { includeArchived: true } })
    archivedRows.value = all.filter(row => !!row.archivedAt)
  } catch (error) { archivedError.value = r1Error(error, t) }
  finally { lifecyclePending.value = false }
}

async function restoreObject(row: ListedObject) {
  archivedError.value = ''
  lifecyclePending.value = true
  try {
    await api.json('/objects/{objectId}/restore', { method: 'POST', params: { objectId: String(row.objectId) } })
    archivedRows.value = archivedRows.value.filter(item => String(item.objectId) !== String(row.objectId))
    await reloadCatalog()
    ElMessage.success(t('工程对象已恢复', 'Object restored'))
  } catch (error) { archivedError.value = r1Error(error, t) }
  finally { lifecyclePending.value = false }
}

// 批量导入弹窗内：草稿行编辑/移除
function editRow(row?: EditableRow) {
  if (!canEdit.value || busy.value) return
  editing.value = { row: row ? { ...row } : {
    rowNo: nextRowNumber(), objectId: '', name: '', parentId: '', kind: '',
  }, fromCatalog: false }
}

function editCatalogObjectInBatch() {
  const item = editableObject.value
  if (!canEdit.value || busy.value || !item) return
  batchImportOpen.value = true
  const saved = rows.value.find(row => row.objectId.trim() === String(item.objectId))
  editing.value = { row: saved ? { ...saved } : {
    rowNo: nextRowNumber(), objectId: String(item.objectId), name: item.name,
    parentId: String(item.parentId), kind: item.kind as EditableRow['kind'],
  }, fromCatalog: true }
}

function saveDraftRow() {
  if (!canEdit.value || !editorValid.value || !editing.value) return
  const { rowNo, objectId, name, parentId, kind } = editing.value.row
  const updated = { rowNo, objectId: objectId.trim(), name: name.trim(), parentId: parentId.trim(), kind }
  const exists = rows.value.some(row => row.rowNo === rowNo)
  rows.value = exists ? rows.value.map(row => row.rowNo === rowNo ? updated : row) : [...rows.value, updated]
  editing.value = undefined
  registryQuery.value = ''
  onlyProblems.value = false
  if (!exists) registryPage.value = Math.ceil(rows.value.length / registryPageSize.value)
  clearPreview()
}

function removeRow() {
  const rowNo = removing.value?.rowNo
  if (!canEdit.value || rowNo === undefined) return
  rows.value = rows.value.filter(row => row.rowNo !== rowNo)
  removing.value = undefined
  clearPreview()
}

function removeConflicts() {
  if (!canEdit.value || busy.value) return
  const numbers = conflictRows.value
  rows.value = rows.value.filter(row => !numbers.has(row.rowNo))
  clearPreview()
}

function toggleRow(rowNo: number) {
  const updated = new Set(selection.value)
  if (updated.has(rowNo)) updated.delete(rowNo)
  else updated.add(rowNo)
  selection.value = updated
}

function selectReady() {
  selection.value = selection.value.size === readyRows.value.length
    ? new Set()
    : new Set(readyRows.value.map(row => row.rowNo))
}

function clearTemplate() {
  template.value = undefined
  useTemplate.value = false
}

function applyMapping() {
  if (!sourceRows.value.length) return
  const original = new Map(sourceBaseline.value.map(row => [row.rowNo, row]))
  const working = new Map(rows.value.map(row => [row.rowNo, row]))
  const remapped = editRows(sourceRows.value, fieldMap.value, defaultParent.value)
  const retained = remapped.flatMap(row => {
    const current = working.get(row.rowNo)
    const baseline = original.get(row.rowNo)
    if (!current || !baseline) return []
    return [{
      rowNo: row.rowNo,
      objectId: current.objectId === baseline.objectId ? row.objectId : current.objectId,
      name: current.name === baseline.name ? row.name : current.name,
      parentId: current.parentId === baseline.parentId ? row.parentId : current.parentId,
      kind: current.kind === baseline.kind ? row.kind : current.kind,
    }]
  })
  rows.value = [...retained, ...rows.value.filter(row => !original.has(row.rowNo))]
  sourceBaseline.value = remapped
  clearPreview()
  notice.value = ['字段映射已应用，保留已编辑的记录。', 'Mapping applied. Edited rows are retained.']
}

async function loadTemplate() {
  if (busy.value || !canEdit.value || !templateId.value.trim() || !templateVersion.value.trim()) return
  busy.value = 'template'
  failure.value = undefined
  const session = bearer.value
  try {
    const loaded = await api.json<RegistryTemplate>('/registry-templates/{templateId}/versions/{version}', {
      params: { templateId: templateId.value, version: templateVersion.value.trim() },
    })
    if (session !== bearer.value) return
    fieldMap.value = { ...loaded.fieldMap }
    applyMapping()
    template.value = loaded
    useTemplate.value = true
    clearPreview()
    notice.value = ['字段模板已载入。', 'The field template is loaded.']
  } catch (error) {
    failure.value = feedback(error)
  } finally {
    busy.value = null
  }
}

async function saveTemplate() {
  if (busy.value || !canEdit.value || !templateId.value.trim() || !templateVersion.value.trim()) return
  const columns = mappingFields.map(field => fieldMap.value[field.key].trim())
  if (columns.some(value => !value) || new Set(columns).size !== columns.length) {
    failure.value = ['请填写四个不同的字段名。', 'Enter four distinct field names.']
    return
  }
  const version = templateVersion.value.trim()
  const body: RegistryTemplate = {
    templateId: templateId.value,
    version,
    fieldMap: Object.fromEntries(mappingFields.map((field, index) => [field.key, columns[index]])) as RegistryFieldMap,
  }
  busy.value = 'template'
  failure.value = undefined
  const session = bearer.value
  try {
    const saved = await api.json<RegistryTemplate>('/registry-templates/{templateId}/versions/{version}', {
      method: 'PUT', params: { templateId: body.templateId, version }, body,
    })
    if (session !== bearer.value) return
    template.value = saved
    savedTemplate.value = { templateId: saved.templateId, version: saved.version }
    fieldMap.value = { ...saved.fieldMap }
    useTemplate.value = true
    clearPreview()
    notice.value = ['字段模板已保存。', 'The field template is saved.']
  } catch (error) {
    failure.value = feedback(error)
  } finally {
    busy.value = null
  }
}

async function runPreview() {
  if (!rows.value.length || busy.value || !canEdit.value) return
  const malformed = rows.value.find(row => !row.objectId.trim() || !row.parentId.trim() || !row.kind || !row.name.trim())
  if (malformed) {
    failure.value = [`请补齐第 ${malformed.rowNo} 行的编号、上级、类别和名称。`,
      `Complete the ID, parent, type and name in row ${malformed.rowNo}.`]
    return
  }
  clearPreview()
  busy.value = 'preview'
  const session = bearer.value
  try {
    const active = template.value
    const body = useTemplate.value && active ? {
      templateRef: { templateId: active.templateId, version: active.version },
      sourceRows: encodeSource(rows.value, active.fieldMap),
    } : {
      rows: rows.value.map(({ rowNo, objectId, parentId, kind, name }): RegistryObject => ({
        rowNo, objectId: objectId.trim(), parentId: parentId.trim(), kind: kind as RegistryObject['kind'], name: name.trim(),
      })),
    }
    const result = await api.json<Preview>('/imports/preview', { method: 'POST', body })
    if (session === bearer.value) preview.value = result
  } catch (error) {
    failure.value = feedback(error)
  } finally {
    busy.value = null
  }
}

async function reloadCatalog() {
  catalogFailure.value = undefined
  catalogReady.value = false
  const session = bearer.value
  if (!auth.session) return
  catalogLoading.value = true
  try {
    const result = await api.json<ListedObject[]>('/objects')
    if (session !== bearer.value) return
    catalog.value = result
    catalogReady.value = true
    void loadZoneProfilesIfNeeded(result, session)
  } catch (error) {
    if (session === bearer.value) catalogFailure.value = feedback(error)
  } finally {
    if (session === bearer.value) catalogLoading.value = false
  }
}

function startCommit() {
  if (!preview.value || !selection.value.size || busy.value || !canEdit.value) return
  const body: CommitBody = { approvedRows: Array.from(selection.value).sort((a, b) => a - b) }
  if (effectiveAt.value) {
    const date = new Date(effectiveAt.value)
    if (!Number.isFinite(date.getTime())) {
      failure.value = ['请选择有效的生效时间。', 'Choose a valid effective date and time.']
      return
    }
    body.effectiveAt = date.toISOString()
  }
  const previewId = preview.value.previewId
  const intent = JSON.stringify([previewId, body])
  const key = intentKeys.get(intent) ?? registryCommandKey()
  intentKeys.set(intent, key)
  void sendCommit({ previewId, key, body })
}

async function sendCommit(submission: Submission) {
  if (busy.value || !canEdit.value) return
  lastSubmission.value = submission
  failure.value = undefined
  notice.value = undefined
  busy.value = 'commit'
  const session = bearer.value
  try {
    const result = await api.json<CommitResult>('/imports/{previewId}/commit', {
      method: 'POST', params: { previewId: submission.previewId }, body: submission.body,
      idempotencyKey: submission.key,
    })
    if (session !== bearer.value) return
    committed.value = result
    await reloadCatalog()
  } catch (error) {
    failure.value = feedback(error)
  } finally {
    busy.value = null
  }
}

watch([() => project.setup?.registry, () => project.setupState?.registryTemplates], () => {
  const configured = project.setup?.registry
  chooseTemplate(configured?.templateId ?? (templateIds.value.length === 1 ? templateIds.value[0] : ''))
}, { immediate: true })
onMounted(reloadCatalog)
watch(bearer, () => {
  savedTemplate.value = undefined
  catalog.value = []
  catalogLoading.value = false
  selectedTreeId.value = ''
  catalogKindFilter.value = 'all'
  directEditor.value = undefined
  editing.value = undefined
  removing.value = undefined
  sourceRows.value = []
  rows.value = []
  sourceBaseline.value = []
  sourceName.value = ''
  defaultParent.value = ''
  batchImportOpen.value = false
  busy.value = null
  clearPreview()
  clearTemplate()
  void reloadCatalog()
})
</script>

<template>
  <section class="registry-page case-page" data-testid="registry-workbench">
    <Teleport defer to="#is3-page-actions">
      <ElButton size="small" :disabled="!canEdit" data-testid="registry-open-import" @click="batchImportOpen = true">
        {{ t('批量导入台账', 'Batch import') }}
      </ElButton>
      <ElButton type="primary" size="small" :disabled="!canEdit" data-testid="registry-open-create" @click="openDirectCreate">
        {{ t('+ 新增对象', '+ New object') }}
      </ElButton>
      <ElButton v-if="canEdit" size="small" :disabled="lifecyclePending" data-testid="registry-archived-open" @click="readArchived">
        {{ t('已停用对象', 'Deactivated objects') }}
      </ElButton>
      <RouterLink to="/iot/onboarding" data-testid="registry-next">
        <ElButton type="success" plain size="small">{{ t('前往设备试采', 'Continue to device sampling') }}</ElButton>
      </RouterLink>
    </Teleport>

    <RoleActionGuard
      :required-roles="['project_admin']"
      action-label-zh="新增、编辑工程对象与批量导入台账"
      action-label-en="creating, editing, and batch importing engineering objects"
    />
    <ElAlert v-if="catalogReady && missingTrialPoints.length" type="warning" :closable="false"
      :title="t('试采缺少测点', 'Missing sampling points')" data-testid="registry-missing-points">
      <code>{{ missingTrialPoints.join(' / ') }}</code>
    </ElAlert>

    <div class="registry-layout">
      <ElCard shadow="never" class="registry-tree-card">
        <template #header>
          <div class="is3-card-head">
            <h2>{{ t('工程对象层级树', 'Engineering object tree') }}</h2>
            <div class="case-row" style="gap: 6px;">
              <ElTag size="small" effect="plain">{{ catalog.length }}</ElTag>
              <ElButton size="small" link @click="reloadCatalog">{{ t('刷新', 'Refresh') }}</ElButton>
            </div>
          </div>
        </template>
        <ElAlert v-if="catalogFailure" :title="t(...catalogFailure)" type="warning" :closable="false" />
        <template v-else>
          <ElButton
            size="small"
            class="tree-all-btn"
            :type="!selectedTreeId ? 'primary' : 'default'"
            :plain="!selectedTreeId"
            data-testid="registry-tree-all"
            @click="selectedTreeId = ''"
          >
            {{ t(`全部工程对象 (${catalog.length})`, `All objects (${catalog.length})`) }}
          </ElButton>
          <ElTree
            :data="treeItems"
            :props="treeProps"
            node-key="objectId"
            :current-node-key="selectedTreeId || undefined"
            default-expand-all
            highlight-current
            :expand-on-click-node="false"
            data-testid="registry-object-tree"
            :empty-text="t('当前项目暂无已入库工程对象。', 'No registered objects in this project yet.')"
            @node-click="(item: ListedObject) => selectedTreeId = String(item.objectId)"
          >
            <template #default="{ data }">
              <span class="registry-tree-label"><code>{{ data.objectId }}</code> · {{ data.name }}</span>
            </template>
          </ElTree>
          <div v-if="selectedObject" class="tree-footer-actions">
            <ElButton
              size="small"
              :disabled="!canEdit || !editableObject || busy !== null"
              data-testid="registry-edit-object"
              @click="editCatalogObjectInBatch"
            >
              {{ t('转入批量草稿编辑', 'Edit in batch draft') }}
            </ElButton>
          </div>
        </template>
      </ElCard>

      <ElCard shadow="never" class="registry-main-card" v-loading="catalogLoading">
        <template #header>
          <div class="is3-card-head">
            <div class="case-row" style="gap: 8px;">
              <h2>{{ t('已入库工程台账', 'Registered engineering objects') }}</h2>
              <ElTag size="small" type="info" effect="plain">{{ t(`${catalogTotal} 条`, `${catalogTotal} items`) }}</ElTag>
              <ElTag v-if="selectedTreeId" size="small" type="primary" closable @close="selectedTreeId = ''">
                {{ t(`节点筛选：${selectedTreeId}`, `Subtree: ${selectedTreeId}`) }}
              </ElTag>
            </div>
            <div class="case-row" style="gap: 8px;">
              <ElButton size="small" :disabled="!canEdit" @click="batchImportOpen = true">
                {{ t('批量导入台账', 'Batch import') }}
              </ElButton>
              <ElButton type="primary" size="small" :disabled="!canEdit" @click="openDirectCreate">
                {{ t('+ 新增对象', '+ New object') }}
              </ElButton>
            </div>
          </div>
        </template>

        <div class="is3-toolbar">
          <div class="is3-toolbar-left">
            <ElInput
              v-model="catalogQuery"
              class="is3-list-search"
              clearable
              :placeholder="t('搜索对象编号、名称或上级编号', 'Search ID, name or parent')"
              :aria-label="t('搜索已入库台账', 'Search registered objects')"
              data-testid="registry-catalog-search"
            />
            <ElSelect
              v-model="catalogKindFilter"
              style="width: 140px;"
              :aria-label="t('按类别筛选', 'Filter by type')"
              data-testid="registry-catalog-kind"
            >
              <ElOption value="all" :label="t('全部类别', 'All types')" />
              <ElOption value="area" :label="t('片区', 'Area')" />
              <ElOption value="facility" :label="t('设施', 'Facility')" />
              <ElOption value="zone" :label="t('设施分区', 'Facility zone')" />
              <ElOption value="entrance" :label="t('入口', 'Entrance')" />
              <ElOption value="point" :label="t('测点', 'Monitor')" />
              <ElOption value="component" :label="t('构件', 'Component')" />
            </ElSelect>
          </div>
        </div>

        <ViewportTable
         :data="pagedCatalog"
          row-key="objectId"
          fill
          data-testid="registry-catalog-table"
          :empty-text="catalogQuery.trim() || catalogKindFilter !== 'all'
            ? t('没有匹配的工程对象。', 'No matching objects.')
            : t('当前项目尚未登记工程对象，请点击「+ 新增对象」或「批量导入台账」。', 'No objects registered yet. Click + New object or Batch import.')"
          @sort-change="catalogList.sortBy">
          <ElTableColumn prop="objectId" sortable="custom" :label="t('对象编号', 'Object ID')" min-width="130">
            <template #default="{ row }"><code>{{ row.objectId }}</code></template>
          </ElTableColumn>
          <ElTableColumn prop="name" sortable="custom" :label="t('对象名称', 'Object name')" min-width="180" show-overflow-tooltip />
          <ElTableColumn prop="kind" sortable="custom" :label="t('类别', 'Type')" width="110">
            <template #default="{ row }">
              <ElTag size="small" effect="light" :type="kindTagType(row.kind)">{{ typeName(row.kind) }}</ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn prop="parentId" sortable="custom" :label="t('上级编号', 'Parent ID')" min-width="120">
            <template #default="{ row }"><code>{{ row.parentId ?? '—' }}</code></template>
          </ElTableColumn>
          <ElTableColumn :label="t('空间范围与来源', 'Boundary & provenance')" min-width="190">
            <template #default="{ row }">
              <template v-if="row.kind === 'zone'">
                <ElTag size="small" :type="zoneProfiles[String(row.objectId)]?.boundarySource === 'simulation' ? 'warning' : 'success'" effect="plain">
                  {{ boundarySourceLabel(zoneProfiles[String(row.objectId)]?.boundarySource) }}
                </ElTag>
                <span v-if="zoneProfiles[String(row.objectId)]?.sourceAsset" class="case-caption" style="margin-left: 6px;">
                  <code>{{ zoneProfiles[String(row.objectId)].sourceAsset?.assetId }}@{{ zoneProfiles[String(row.objectId)].sourceAsset?.version }}</code>
                  <template v-if="zoneProfiles[String(row.objectId)].sourceFeatureId"> · {{ zoneProfiles[String(row.objectId)].sourceFeatureId }}</template>
                </span>
              </template>
              <span v-else class="case-caption">—</span>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('操作', 'Actions')" width="245" fixed="right">
            <template #default="{ row }">
              <ElButton
                link
                type="primary"
                :disabled="!canEdit || !isEditableCatalogItem(row) || busy !== null"
                :data-testid="`registry-catalog-edit-${row.objectId}`"
                @click="openDirectEdit(row)"
              >
                {{ t('编辑资料', 'Edit') }}
              </ElButton>
              <ElButton v-if="canEdit" link type="danger" :disabled="lifecyclePending"
                :data-testid="'registry-archive-' + String(row.objectId)" @click="requestArchive(row, true)">{{ t('停用', 'Deactivate') }}</ElButton>
              <RouterLink v-if="['area','facility','zone','entrance','component'].includes(row.kind)"
                class="registry-result-link" :data-testid="'registry-spatial-result-' + row.objectId"
                :to="{ name: 'P12', query: { view: 'spatial', objectId: row.objectId } }">
                {{ t('查看空间成果', 'View spatial results') }}
              </RouterLink>
            </template>
          </ElTableColumn>
        </ViewportTable>

        <ElPagination
          v-model:current-page="catalogPage"
          v-model:page-size="catalogPageSize"
          :total="catalogTotal"
          :page-sizes="[10, 20, 50]"
          :pager-count="5"
          layout="total, sizes, prev, pager, next"
          small
          class="is3-list-pagination"
          data-testid="registry-catalog-pagination"
        />
      </ElCard>
    </div>

    <!-- 单条新增 / 编辑对象对话框（直接一步预检并提交入库） -->
    <ReferenceBlockDialog :model-value="!!archiveTarget" :title="t('停用工程对象 · 引用预检', 'Deactivate object · Reference check')"
      :message="archiveCheck" :label="archiveTarget?.name ?? ''" :references="referenceRows" :pending="lifecyclePending"
      :blocked="archiveBlocked" :action="t('确认停用', 'Deactivate object')"
      @update:model-value="open => { if (!open) archiveTarget = undefined }"
      @confirm="archiveTarget && requestArchive(archiveTarget, false)" />
    <ElDrawer v-model="archivedOpen" :title="t('已停用对象', 'Deactivated objects')" size="min(555px, 95vw)" append-to-body>
      <ElAlert v-if="archivedError" type="error" :title="archivedError" :closable="false" />
      <ElTable v-loading="lifecyclePending" :data="archivedRows" row-key="objectId" size="small"
        :empty-text="t('当前工程没有已停用对象。', 'No deactivated objects in this project.')">
        <ElTableColumn prop="name" :label="t('对象', 'Object')" min-width="120" />
        <ElTableColumn prop="objectId" :label="t('编号', 'ID')" min-width="115" />
        <ElTableColumn :label="t('操作', 'Actions')" min-width="75">
          <template #default="{ row }"><ElButton type="primary" link :disabled="lifecyclePending"
            :data-testid="'registry-restore-' + String(row.objectId)" @click="restoreObject(row)">{{ t('恢复', 'Restore') }}</ElButton></template>
        </ElTableColumn>
      </ElTable>
    </ElDrawer>

    <ElDialog
      :model-value="!!directEditor"
      :title="directEditor?.isEdit ? t('编辑工程对象资料', 'Edit engineering object') : t('新增工程对象', 'Create engineering object')"
      width="min(520px, 94vw)"
      append-to-body
      @update:model-value="(open: boolean) => { if (!open) directEditor = undefined }"
    >
      <ElForm v-if="directEditor" id="registry-direct-form" label-position="top" class="registry-row-form" @submit.prevent="saveDirectObject">
        <ElFormItem :label="t('对象编号', 'Object ID')">
          <ElInput v-model.trim="directEditor.row.objectId" :readonly="directEditor.isEdit" data-testid="registry-direct-id" :placeholder="t('留空自动生成', 'Leave blank to generate')" />
        </ElFormItem>
        <ElFormItem :label="t('对象名称', 'Object name')" required>
          <ElInput v-model.trim="directEditor.row.name" data-testid="registry-direct-name" />
        </ElFormItem>
        <ElFormItem :label="t('上级对象', 'Parent object')">
          <ElSelect
            v-model="directEditor.row.parentId"
            filterable
            allow-create
            clearable
            default-first-option
            :placeholder="t('选择或输入上级编号', 'Select or enter parent ID')"
            data-testid="registry-direct-parent"
          >
            <ElOption v-for="item in parentOptions" :key="item.id" :value="item.id" :label="`${item.id} · ${item.name}`" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('对象类别', 'Object type')" required>
          <ElSelect v-model="directEditor.row.kind" :placeholder="t('选择类别', 'Select type')" data-testid="registry-direct-kind">
            <ElOption v-for="kind in registryKinds" :key="kind" :value="kind" :label="typeName(kind)" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('对象简介', 'Description')" class="full-span">
          <ElInput v-model.trim="directEditor.description" type="textarea" data-testid="registry-direct-description" />
        </ElFormItem>
        <div class="full-span">
          <ElFormItem :label="t('扩展属性字典', 'Attribute dictionary')">
            <ElSelect :model-value="attributeKey" :disabled="attributesUnavailable" :loading="attributesLoading"
              clearable data-testid="registry-attribute-dictionary" :placeholder="t('选择已发布的通用字典版本', 'Select a published general dictionary version')"
              @update:model-value="selectAttributeDictionary">
              <ElOption v-for="dictionary in dictionaries" :key="dictionaryKey(dictionary.dictCode, dictionary.version)"
                :value="dictionaryKey(dictionary.dictCode, dictionary.version)"
                :label="dictionary.label + ' · ' + dictionary.dictCode + ' · v' + dictionary.version" />
            </ElSelect>
          </ElFormItem>
          <ElAlert v-if="attributesUnavailable" :closable="false" type="warning"
            :title="t('扩展属性暂不可读，可继续修改对象基本信息。', 'Attributes are unavailable. You can still edit the object’s basic information.')" />
          <DictionaryValueFields v-if="attributeDictionary" :fields="attributeDictionary.fields" :model-value="attributeValues"
            :locale="locale" :disabled="!!busy" @update:model-value="setAttributeValues" />
        </div>
        <template v-if="directEditor.row.kind === 'zone'">
          <div class="full-span" style="border-top: 1px solid var(--line); padding-top: 10px; display: flex; justify-content: space-between; align-items: center; gap: 8px; flex-wrap: wrap;">
            <strong>{{ t('设施分区空间范围与边界来源', 'Zone boundary & provenance') }}</strong>
            <ElButton v-if="project.setup?.profile?.surveyedFacility?.replay" size="small" :loading="loadingReplayZones"
              data-testid="registry-zone-import-replay" @click="importReplayZoneBoundary()">
              {{ t('引用当前模拟资产边界', 'Import simulation boundary') }}
            </ElButton>
          </div>
          <ElFormItem :label="t('边界来源', 'Boundary source')">
            <ElSelect v-model="directEditor.zone.boundarySource" data-testid="registry-zone-boundary-source">
              <ElOption value="simulation" :label="t('模拟划分（引用模拟资产）', 'Simulation boundary')" />
              <ElOption value="survey" :label="t('测绘边界', 'Surveyed boundary')" />
              <ElOption value="model_feature" :label="t('模型要素', 'Model feature')" />
              <ElOption value="manual" :label="t('人工绘制', 'Manual boundary')" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('坐标参考（CRS）', 'Coordinate reference')">
            <ElInput v-model.trim="directEditor.zone.crs" placeholder="facility-local-ENU" data-testid="registry-zone-crs" />
          </ElFormItem>
          <ElFormItem :label="t('高程基准', 'Vertical datum')">
            <ElInput v-model.trim="directEditor.zone.verticalDatum" placeholder="HKPD" data-testid="registry-zone-datum" />
          </ElFormItem>
          <ElFormItem :label="t('源分区 / 要素编号', 'Source zone / feature ID')">
            <ElInput v-model.trim="directEditor.zone.sourceFeatureId" placeholder="NW / MID / SE" data-testid="registry-zone-feature" />
          </ElFormItem>
          <ElFormItem :label="t('来源资产编号', 'Source asset ID')">
            <ElInput v-model.trim="directEditor.zone.sourceAssetId" placeholder="SHATIN-NS23-REPLAY" data-testid="registry-zone-asset-id" />
          </ElFormItem>
          <ElFormItem :label="t('来源资产版本', 'Source asset version')">
            <ElInput v-model.trim="directEditor.zone.sourceAssetVersion" placeholder="1" data-testid="registry-zone-asset-version" />
          </ElFormItem>
          <ElFormItem :label="t('面积（m²，可选）', 'Area (m², optional)')">
            <ElInput v-model.trim="directEditor.zone.areaM2" placeholder="70.712" data-testid="registry-zone-area" />
          </ElFormItem>
          <ElFormItem class="full-span" :label="t('空间范围几何 JSON（含 ring 或 GeoJSON）', 'Spatial boundary JSON')">
            <ElInput v-model="directEditor.zone.geometryText" type="textarea" :rows="3"
              placeholder='{"type":"Polygon","ring":[[-15.9,10.7],[-2.9,6.4],[-6.6,2.2]]}' data-testid="registry-zone-geometry" />
          </ElFormItem>
        </template>
        <ElAlert v-if="directError" class="full-span" :title="t(...directError)" type="error" show-icon :closable="false" />
        <p class="case-caption full-span">
          {{ t('保存时自动执行服务端校验并幂等写入当前工程台账。', 'Validates on the server and commits idempotently to the current project registry.') }}
        </p>
      </ElForm>
      <template #footer>
        <ElButton @click="directEditor = undefined">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton
          type="primary"
          native-type="submit"
          form="registry-direct-form"
          :loading="busy === 'direct'"
          :disabled="!directValid || !canEdit || busy !== null"
          data-testid="registry-direct-save"
        >
          {{ t('保存并入库', 'Save & commit') }}
        </ElButton>
      </template>
    </ElDialog>

    <!-- 批量导入台账与冲突预检对话框 -->
    <ElDialog
      v-model="batchImportOpen"
      :title="t('批量导入台账与冲突预检', 'Batch Registry Import & Conflict Check')"
      width="min(1180px, 95vw)"
      top="4vh"
      append-to-body
      destroy-on-close
      data-testid="registry-import-dialog"
    >
      <div class="batch-dialog-body">
        <div class="is3-toolbar batch-top-bar">
          <div class="is3-toolbar-left">
            <input
              ref="uploadInput"
              type="file"
              accept=".csv,.xlsx,text/csv,application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
              hidden
              :disabled="busy !== null || !canEdit"
              :aria-label="t('选择台账文件', 'Choose a registry file')"
              data-testid="registry-file"
              @change="receiveFile"
            >
            <ElButton size="small" :disabled="busy !== null || !canEdit" @click="uploadInput?.click()">
              {{ t('选择上传 (CSV / XLSX)', 'Upload CSV / XLSX') }}
            </ElButton>
            <ElButton v-if="importSample" size="small" data-testid="registry-load-sample" :disabled="busy !== null || !canEdit" @click="loadSample">
              {{ t('载入工程台账样例', 'Load project registry sample') }}
            </ElButton>
            <ElButton size="small" data-testid="registry-add" :disabled="busy !== null || !canEdit" @click="editRow()">
              {{ t('新增台账行', 'Add registry row') }}
            </ElButton>
            <ElButton
              type="primary"
              size="small"
              data-testid="registry-preview"
              :loading="busy === 'preview'"
              :disabled="!rows.length || busy !== null || !canEdit"
              @click="runPreview"
            >
              {{ t('预览导入', 'Preview import') }}
            </ElButton>
            <ElButton v-if="conflictRows.size" size="small" data-testid="registry-remove-conflicts" :disabled="busy !== null || !canEdit" @click="removeConflicts">
              {{ t('移除冲突行', 'Remove conflicting rows') }}
            </ElButton>
          </div>
          <DataTemplateBar category="registry" :context="{ rootParentId }" />
        </div>

        <ElAlert v-if="failure" :title="t(...failure)" type="error" show-icon :closable="false" />
        <ElAlert v-if="notice" :title="t(...notice)" type="success" :closable="false" />

        <div class="batch-import-grid">
          <ElCard shadow="never">
            <template #header>
              <div class="is3-card-head">
                <div class="case-row" style="gap: 8px;">
                  <h2>{{ t('待导入草稿检查表', 'Import draft review') }}</h2>
                  <ElTag v-if="preview" size="small" type="success">{{ t(`${readyRows.length} 条可提交`, `${readyRows.length} ready`) }}</ElTag>
                  <ElTag v-if="preview && problems" size="small" type="warning">{{ t(`${problems} 条待处理`, `${problems} need review`) }}</ElTag>
                </div>
                <ElCheckbox v-if="preview" v-model="onlyProblems">{{ t('仅显示异常待处理行', 'Only rows requiring review') }}</ElCheckbox>
              </div>
            </template>

            <template v-if="rows.length">
              <div class="is3-toolbar">
                <ElInput
                  v-model="registryQuery"
                  class="is3-list-search"
                  clearable
                  :placeholder="t('搜索台账行', 'Search registry rows')"
                  :aria-label="t('搜索台账行', 'Search registry rows')"
                  data-testid="registry-search"
                />
                <span v-if="sourceName" class="case-caption">{{ sourceName }} · {{ t(`${rows.length} 条记录`, `${rows.length} records`) }}</span>
              </div>
              <ViewportTable
               :data="pagedRows"
                row-key="rowNo"

                :empty-text="t('没有匹配的台账行。', 'No matching registry rows.')"
                @sort-change="registryList.sortBy">
                <ElTableColumn width="44">
                  <template #header>
                    <ElCheckbox
                      data-testid="registry-approve-all"
                      :aria-label="t('全选可提交行', 'Select all ready rows')"
                      :title="t('覆盖本次导入的所有可提交行', 'Includes ready rows across the import')"
                      :model-value="readyRows.length > 0 && selection.size === readyRows.length"
                      :disabled="!readyRows.length || busy !== null || !!committed || !canEdit"
                      @change="selectReady"
                    />
                  </template>
                  <template #default="{ row }">
                    <ElCheckbox
                      :aria-label="t(`批准第 ${row.rowNo} 行`, `Approve row ${row.rowNo}`)"
                      :model-value="selection.has(row.rowNo)"
                      :disabled="!isReady(rowStatuses.get(row.rowNo)) || busy !== null || !!committed || !canEdit"
                      @change="toggleRow(row.rowNo)"
                    />
                  </template>
                </ElTableColumn>
                <ElTableColumn prop="rowNo" sortable="custom" :label="t('行', 'Row')" width="52" />
                <ElTableColumn prop="objectId" sortable="custom" :label="t('对象编号', 'Object ID')" min-width="112" show-overflow-tooltip />
                <ElTableColumn prop="parentId" sortable="custom" :label="t('上级编号', 'Parent ID')" min-width="102" show-overflow-tooltip />
                <ElTableColumn prop="kind" sortable="custom" :label="t('类别', 'Type')" min-width="84">
                  <template #default="{ row }">{{ typeName(row.kind) }}</template>
                </ElTableColumn>
                <ElTableColumn prop="name" sortable="custom" :label="t('名称', 'Name')" min-width="136" show-overflow-tooltip />
                <ElTableColumn :label="t('检查状态', 'Review status')" min-width="126">
                  <template #default="{ row }">
                    <ElTag
                      :data-testid="'registry-row-' + row.rowNo"
                      :data-state="rowStatuses.get(row.rowNo)?.status ?? 'unchecked'"
                      :type="rowStatuses.get(row.rowNo)?.status === 'conflict' ? 'danger' : isReady(rowStatuses.get(row.rowNo)) ? 'success' : 'warning'"
                      size="small"
                    >
                      {{ statusName(rowStatuses.get(row.rowNo)) }}
                    </ElTag>
                    <small class="registry-detail">{{ statusDetail(rowStatuses.get(row.rowNo)) }}</small>
                  </template>
                </ElTableColumn>
                <ElTableColumn :label="t('操作', 'Actions')" width="102" fixed="right">
                  <template #default="{ row }">
                    <ElButton link type="primary" :aria-label="t(`编辑第 ${row.rowNo} 行`, `Edit row ${row.rowNo}`)" :disabled="busy !== null || !canEdit" @click="editRow(row)">
                      {{ t('编辑', 'Edit') }}
                    </ElButton>
                    <ElButton link type="danger" :aria-label="t(`移除第 ${row.rowNo} 行`, `Remove row ${row.rowNo}`)" :disabled="busy !== null || !canEdit" @click="removing = row">
                      {{ t('移除', 'Remove') }}
                    </ElButton>
                  </template>
                </ElTableColumn>
              </ViewportTable>
              <ElPagination
                v-model:current-page="registryPage"
                v-model:page-size="registryPageSize"
                :total="registryTotal"
                :page-sizes="[10, 20, 50]"
                :pager-count="5"
                layout="total, sizes, prev, pager, next"
                small
                class="is3-list-pagination"
                data-testid="registry-pagination"
              />
            </template>
            <ElEmpty
              v-else
              :image-size="48"
              :description="t('请选择 UTF-8 CSV 或官方 5 行表头 XLSX 文件，也可以下载右上角模板或手工新增台账行。',
                'Upload UTF-8 CSV or 5-row header XLSX, download a template above, or add rows manually.')"
            />
          </ElCard>

          <ElCard shadow="never">
            <template #header><h2 class="card-title">{{ t('字段映射与提交条件', 'Field mapping & commit') }}</h2></template>
            <ElForm label-position="top">
              <ElFormItem :label="t('台账模板', 'Registry template')">
                <ElSelect v-model="templateId" filterable allow-create default-first-option clearable
                  :placeholder="t('选择或输入模板编号', 'Select or enter an ID')" :disabled="busy !== null || !canEdit"
                  data-testid="registry-template-id" @change="chooseTemplate">
                  <ElOption v-for="id in templateIds" :key="id" :value="id" :label="id" />
                </ElSelect>
              </ElFormItem>
              <ElFormItem :label="t('模板版本', 'Template version')">
                <ElSelect v-model="templateVersion" filterable allow-create default-first-option clearable
                  :placeholder="t('选择或输入版本', 'Select or enter a version')" :disabled="busy !== null || !canEdit || !templateId"
                  data-testid="registry-template-version" @change="clearTemplate">
                  <ElOption v-for="version in templateVersions" :key="version" :value="version" :label="version" />
                </ElSelect>
              </ElFormItem>
              <ElFormItem v-for="field in mappingFields" :key="field.key" :label="t(field.zh, field.en)">
                <ElInput v-model="fieldMap[field.key]" :disabled="busy !== null || !canEdit" @input="clearTemplate" />
              </ElFormItem>
              <ElFormItem :label="t('缺省上级对象', 'Parent for unmapped rows')">
                <ElSelect v-model="defaultParent" filterable clearable :disabled="busy !== null || !sourceRows.length || !canEdit"
                  :placeholder="t('逐行指定', 'Set per row')" data-testid="registry-default-parent"
                  @change="applyMapping">
                  <ElOption v-for="item in catalog" :key="String(item.objectId)" :value="String(item.objectId)"
                    :label="`${item.objectId} · ${item.name}`" />
                </ElSelect>
              </ElFormItem>
              <div class="case-row registry-controls">
                <ElButton size="small" :disabled="busy !== null || !sourceRows.length || !canEdit" @click="applyMapping">{{ t('应用字段对应', 'Apply mapping') }}</ElButton>
                <ElButton size="small" data-testid="registry-load-template" :disabled="busy !== null || !templateId.trim() || !templateVersion.trim() || !canEdit" @click="loadTemplate">{{ t('读取模板', 'Load template') }}</ElButton>
                <ElButton size="small" data-testid="registry-save-template" :disabled="busy !== null || !templateId.trim() || !templateVersion.trim() || !canEdit" @click="saveTemplate">{{ t('保存模板', 'Save template') }}</ElButton>
              </div>
              <ElCheckbox v-if="template" v-model="useTemplate" :disabled="busy !== null || !canEdit" @change="clearPreview">
                {{ t('使用此字段模板预览', 'Use this template for preview') }}
              </ElCheckbox>
              <ElFormItem :label="t('生效时间（可选，本地时间）', 'Effective date and time (optional, local)')">
                <ElDatePicker
                  v-model="effectiveAt"
                  type="datetime"
                  value-format="YYYY-MM-DDTHH:mm:ss"
                  data-testid="registry-effective-at"
                  :disabled="busy !== null || !!committed || !canEdit"
                />
              </ElFormItem>
              <p class="case-caption">{{ t(`已选 ${selection.size} 条审核通过的记录。`, `${selection.size} reviewed records selected.`) }}</p>
              <div class="case-row registry-controls" style="margin-top: 8px;">
                <ElButton
                  type="primary"
                  data-testid="registry-commit"
                  :loading="busy === 'commit'"
                  :disabled="!selection.size || !preview || busy !== null || !!committed || !canEdit"
                  @click="startCommit"
                >
                  {{ t('提交已选记录', 'Submit selected records') }}
                </ElButton>
                <ElButton v-if="lastSubmission" data-testid="registry-retry" :disabled="busy !== null || !canEdit" @click="sendCommit(lastSubmission)">
                  {{ t('重试同一提交', 'Retry the same submission') }}
                </ElButton>
              </div>
              <ElAlert
                v-if="committed"
                type="success"
                data-testid="registry-receipt"
                :closable="false"
                :title="t(`已提交 ${committed.objectIds.length} 条记录`, `${committed.objectIds.length} records submitted`)"
              >
                <small>{{ committed.batchId }}</small>
              </ElAlert>
            </ElForm>
          </ElCard>
        </div>
      </div>
      <template #footer>
        <ElButton @click="batchImportOpen = false">{{ t('关闭导入窗口', 'Close') }}</ElButton>
      </template>
    </ElDialog>

    <!-- 批量导入草稿行编辑弹窗 -->
    <ElDialog
      :model-value="!!editing"
      :title="editing && (editing.fromCatalog || rows.some(row => row.rowNo === editing?.row.rowNo))
        ? t('编辑台账行', 'Edit registry row') : t('新增台账行', 'Add registry row')"
      width="min(520px, 94vw)"
      append-to-body
      @update:model-value="(open: boolean) => { if (!open) editing = undefined }"
    >
      <ElForm v-if="editing" id="registry-row-form" label-position="top" class="registry-row-form" @submit.prevent="saveDraftRow">
        <ElFormItem :label="t('对象编号', 'Object ID')" required>
          <ElInput v-model.trim="editing.row.objectId" :readonly="editing.fromCatalog" data-testid="registry-row-id" />
        </ElFormItem>
        <ElFormItem :label="t('名称', 'Name')" required>
          <ElInput v-model.trim="editing.row.name" data-testid="registry-row-name" />
        </ElFormItem>
        <ElFormItem :label="t('上级对象', 'Parent object')" required>
          <ElSelect
            v-model="editing.row.parentId"
            filterable
            allow-create
            clearable
            default-first-option
            :placeholder="t('搜索或输入上级编号', 'Find or enter a parent ID')"
            data-testid="registry-row-parent"
          >
            <ElOption v-for="item in parentOptions" :key="item.id" :value="item.id" :label="`${item.id} · ${item.name}`" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('对象类别', 'Object type')" required>
          <ElSelect v-model="editing.row.kind" :placeholder="t('选择类别', 'Select a type')" data-testid="registry-row-kind">
            <ElOption v-for="kind in registryKinds" :key="kind" :value="kind" :label="typeName(kind)" />
          </ElSelect>
        </ElFormItem>
        <p class="case-caption full-span">{{ t('保存后重新预览，再提交已选记录。', 'After saving, preview again and submit the selected rows.') }}</p>
      </ElForm>
      <template #footer>
        <ElButton @click="editing = undefined">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" native-type="submit" form="registry-row-form" :disabled="!editorValid || !canEdit" data-testid="registry-row-save">
          {{ t('保存到本批', 'Save to this batch') }}
        </ElButton>
      </template>
    </ElDialog>

    <!-- 批量导入草稿行移除确认弹窗 -->
    <ElDialog
      :model-value="!!removing"
      :title="t('移除台账行', 'Remove registry row')"
      width="min(450px, 94vw)"
      append-to-body
      @update:model-value="(open: boolean) => { if (!open) removing = undefined }"
    >
      <p v-if="removing"><strong>{{ removing.objectId }}</strong> · {{ removing.name }}</p>
      <p>{{ t('此操作只移除本批草稿里的记录。', 'This removes the row from this import draft.') }}</p>
      <template #footer>
        <ElButton @click="removing = undefined">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="danger" :disabled="!canEdit" data-testid="registry-remove-confirm" @click="removeRow">
          {{ t('确认移除', 'Remove row') }}
        </ElButton>
      </template>
    </ElDialog>
  </section>
</template>

<style scoped>
.registry-result-link { display: inline-block; margin-inline-start: 7px; overflow-wrap: anywhere; }
.card-title { margin: 0; font-size: 14px; font-weight: 600; }
.registry-layout {
  display: grid;
  gap: 14px;
  grid-template-columns: minmax(235px, 280px) minmax(0, 1fr);
  align-items: stretch;
}
.registry-tree-card :deep(.el-card__body),
.registry-main-card :deep(.el-card__body) {
  display: flex;
  flex-direction: column;
  gap: 10px;
}
.tree-all-btn { width: 100%; justify-content: flex-start; }
.tree-footer-actions { padding-top: 8px; border-top: 1px solid var(--line); }
.registry-tree-label { min-width: 0; overflow: hidden; text-overflow: ellipsis; }
.batch-dialog-body { display: grid; gap: 12px; }
.batch-top-bar { margin-bottom: 0; }
.batch-import-grid {
  display: grid;
  gap: 14px;
  grid-template-columns: minmax(0, 2.2fr) minmax(240px, 1fr);
  align-items: start;
}
.registry-controls { margin-bottom: 8px; }
.registry-controls .el-button { margin-left: 0; }
.registry-row-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px 12px; }
.registry-row-form .full-span { grid-column: 1 / -1; }
.registry-detail { display: block; white-space: normal; color: var(--muted); }
.registry-page :deep(.el-form-item) { margin-bottom: 10px; }
@media (max-width: 980px) {
  .registry-layout, .batch-import-grid { grid-template-columns: 1fr; }
}
</style>
