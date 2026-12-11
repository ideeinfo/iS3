<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components, operations } from '../../generated/platform.openapi'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import DataTemplateBar from '../../components/DataTemplateBar.vue'
import { useWorkbench } from '../../workbench/context'
import { useClientList } from '../../workbench/useClientList'

type Dictionary = components['schemas']['MetaDictionary']
type Field = Dictionary['fields'][number]
type DraftDictionary = Omit<Dictionary, 'fields'> & { fields: (Field & { id: number })[] }
type Published = operations['publishDictionary']['responses'][201]['content']['application/json']
type SortOrder = 'ascending' | 'descending'

const { api, auth, bearer, locale, t } = useWorkbench()
const importInput = ref<HTMLInputElement>()
const labels = ['ts_identity', 'ts_time', 'ts_field'] as const
const dataTypes = ['string', 'timestamp', 'integer', 'double', 'boolean'] as const

const published = ref<Dictionary[]>([])
const catalogLoading = ref(false)
const catalogError = ref(false)
const kindFilter = ref<'all' | 'timeseries' | 'general'>('all')
let nextFieldId = 0
const draftField = (field: Field) => ({ ...field, id: ++nextFieldId })

const catalog = computed(() => published.value.filter(row => kindFilter.value === 'all' || row.kind === kindFilter.value))
const emptyText = computed(() => {
  if (catalogError.value || catalogLoading.value) return ''
  return published.value.length
    ? t('没有匹配的字典。', 'No matching dictionaries.')
    : t('本工程尚未发布字典。', 'No published dictionaries in this project.')
})

const { query, page, pageSize, items, total, sortBy } = useClientList(catalog, {
  text: row => [row.dictCode, row.label, `v${row.version}`],
  sortFields: {
    dictCode: row => row.dictCode,
    label: row => row.label,
    kind: row => row.kind,
    version: row => row.version,
  },
  defaultSort: { prop: 'dictCode', order: 'ascending' },
})
const order = ref<SortOrder>('ascending')
watch(order, value => sortBy({ prop: 'dictCode', order: value }))
watch(kindFilter, () => { page.value = 1 })

function rowKey(row: Dictionary) {
  return JSON.stringify([row.dictCode, row.version])
}

const selected = ref('')
const selectedRow = computed(() =>
  catalog.value.find(row => rowKey(row) === selected.value) ?? catalog.value[0],
)
const detailTab = ref<'fields' | 'schema' | 'payload'>('fields')

// 弹窗状态：新建/编辑发布字典弹窗 + 导入 JSON 弹窗
const editorOpen = ref(false)
const importOpen = ref(false)
const blankDictionary = (): Dictionary => ({ dictCode: '', version: '1', label: '', kind: 'general', fields: [] })
const draft = ref<DraftDictionary>({ ...blankDictionary(), fields: [] })
const canPublish = computed(() => auth.session?.role === 'project_admin')
const checked = ref(false)
const confirmStringTsField = ref(false)
const stringTsFields = computed(() =>
  draft.value.fields.filter(f => f.tag === 'ts_field' && f.dataType === 'string').map(f => f.code.trim() || f.name.trim() || '(unnamed)'),
)
const missingUnitFields = computed(() =>
  draft.value.fields
    .filter(f => (f.tag === 'ts_field' || f.dataType === 'double' || f.dataType === 'integer') && !(f.unit ?? '').trim())
    .map(f => f.code.trim() || f.name.trim() || '(unnamed)'),
)
const receipt = ref<Published>()
const error = ref('')
const busy = ref(false)
let contextVersion = 0
let last: { key: string; body: string } | undefined

const payload = computed<Dictionary>(() => ({
  dictCode: draft.value.dictCode.trim(),
  version: draft.value.version.trim(),
  kind: draft.value.kind,
  label: draft.value.label.trim(),
  fields: draft.value.fields.map(({ code, name, nameEn, unit, id: _id, ...field }) => ({
    ...field, code: code.trim(), name: name.trim(), ...(nameEn?.trim() ? { nameEn: nameEn.trim() } : {}),
    ...(unit?.trim() ? { unit: unit.trim() } : {}),
  })),
}))
const serialized = computed(() => JSON.stringify(payload.value))
const incompleteHeader = computed(() => !payload.value.dictCode || !payload.value.version || !payload.value.label)
const incompleteFields = computed(() => !payload.value.fields.length || payload.value.fields.some(field => !field.code || !field.name))
const duplicateCodes = computed(() => {
  const seen = new Set<string>()
  const duplicates = new Set<string>()
  for (const { code } of payload.value.fields) {
    if (!code) continue
    if (seen.has(code)) duplicates.add(code)
    seen.add(code)
  }
  return duplicates
})
const timeFields = computed(() => payload.value.fields.filter(field => field.tag === 'ts_time'))
const timeTypeInvalid = computed(() => draft.value.kind === 'timeseries' && timeFields.value.length > 0 &&
  (timeFields.value.length !== 1 || timeFields.value[0].dataType !== 'timestamp'))
const rules = computed(() => [
  { tag: 'ts_identity', description: t('关联设备或测点，至少一个', 'At least one device or point identifier'),
    ready: payload.value.fields.some(field => field.tag === 'ts_identity') },
  { tag: 'ts_time', description: t('恰好一个采集时间，类型为 timestamp', 'Exactly one sampling timestamp'),
    ready: timeFields.value.length === 1 && !timeTypeInvalid.value },
  { tag: 'ts_field', description: t('标注记录的量值，至少一个', 'At least one observed value'),
    ready: payload.value.fields.some(field => field.tag === 'ts_field') },
])
const missing = computed(() => draft.value.kind === 'timeseries'
  ? rules.value.filter(rule => !rule.ready && (rule.tag !== 'ts_time' || !timeTypeInvalid.value)).map(rule => rule.tag) : [])
const canSubmit = computed(() => canPublish.value && !busy.value && !catalogLoading.value && !receipt.value && !incompleteHeader.value &&
  !incompleteFields.value && !duplicateCodes.value.size && !missing.value.length && !timeTypeInvalid.value)

function buildSchema(dict: Dictionary) {
  return {
    title: dict.label,
    type: 'object',
    required: dict.fields.filter(field => field.required).map(field => field.code),
    properties: Object.fromEntries(dict.fields.filter(field => field.code).map(field => [field.code, {
      title: field.name,
      type: field.dataType === 'double' ? 'number' : field.dataType === 'timestamp' ? 'string' : field.dataType,
      ...(field.dataType === 'timestamp' ? { format: 'date-time' } : {}),
      'x-role': field.tag,
      ...(field.unit ? { 'x-unit': field.unit } : {}),
    }])),
  }
}

async function refreshCatalog(signal?: AbortSignal) {
  const requestContext = contextVersion
  catalogLoading.value = true
  catalogError.value = false
  try {
    const result = await api.json<Dictionary[]>('/dictionaries', { signal })
    if (requestContext === contextVersion && !signal?.aborted) {
      if (!Array.isArray(result)) throw new Error('DICTIONARY_CATALOG')
      published.value = result
    }
  } catch {
    if (requestContext === contextVersion && !signal?.aborted) catalogError.value = true
  } finally {
    if (requestContext === contextVersion && !signal?.aborted) catalogLoading.value = false
  }
}

watch(bearer, (session, _, onCleanup) => {
  contextVersion += 1
  busy.value = false
  editorOpen.value = false
  importOpen.value = false
  error.value = ''
  receipt.value = undefined
  last = undefined
  published.value = []
  selected.value = ''
  catalogError.value = false
  catalogLoading.value = false
  if (!session) return
  if (auth.session?.role !== 'project_admin' && !auth.session?.allowedRoles.includes('viewer')) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  void refreshCatalog(controller.signal)
}, { flush: 'sync', immediate: true })

watch(serialized, () => {
  error.value = ''
  receipt.value = undefined
}, { flush: 'sync' })

function labelFor(tag: Field['tag']) {
  return {
    attr: t('普通属性', 'Attribute'), ts_identity: t('测点或设备标识', 'Point or device identifier'),
    ts_time: t('采集时间', 'Sampling time'), ts_field: t('时序量值', 'Time series value'),
  }[tag]
}

function setDraft(dictionary: Dictionary) {
  draft.value = { ...dictionary, fields: dictionary.fields.map(draftField) }
  checked.value = false
  confirmStringTsField.value = false
  receipt.value = undefined
  error.value = ''
}

function selectRow(row: Dictionary) {
  selected.value = rowKey(row)
}

function addField() {
  if (!canPublish.value) return
  draft.value.fields.push(draftField({ code: '', name: '', dataType: 'string', tag: 'attr' }))
}

function openCreateDictionary() {
  setDraft(blankDictionary())
  addField()
  editorOpen.value = true
}

function openCopyVersion(sourceDict: Dictionary) {
  const candidates = published.value.filter(item => item.dictCode === sourceDict.dictCode)
    .map(item => item.version).filter(value => /^\d+$/u.test(value)).map(Number).filter(Number.isSafeInteger)
  const next = Math.max(0, ...candidates) + 1
  setDraft({ ...sourceDict, version: /^\d+$/u.test(sourceDict.version) && Number.isSafeInteger(next) ? String(next) : '' })
  editorOpen.value = true
}

async function importDictionaryJson(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file || !canPublish.value) return
  const requestContext = contextVersion
  try {
    const text = await file.text()
    if (requestContext !== contextVersion) return
    const raw = JSON.parse(text) as {
      dictCode?: string; version?: string; label?: string; kind?: string; dictCategory?: string
      fields?: Array<{ code?: string; name?: string; label?: string; dataType?: string; type?: string; tag?: string; unit?: string }>
    }
    const kind = (raw.kind ?? raw.dictCategory) === 'timeseries' ? 'timeseries' : 'general'
    const mapType = (val?: string): Field['dataType'] => {
      if (val === 'timestamp' || val === 'datetime') return 'timestamp'
      if (val === 'integer') return 'integer'
      if (val === 'double' || val === 'number') return 'double'
      return 'string'
    }
    const mapTag = (val?: string): Field['tag'] =>
      val === 'ts_identity' || val === 'ts_time' || val === 'ts_field' ? val : 'attr'
    const parsedFields: Field[] = (raw.fields ?? []).map(f => ({
      code: String(f.code ?? '').trim(),
      name: String(f.name ?? f.label ?? f.code ?? '').trim(),
      dataType: mapType(f.dataType ?? f.type),
      tag: mapTag(f.tag),
      ...(f.unit ? { unit: String(f.unit) } : {}),
    }))
    if (!parsedFields.length) throw new Error('EMPTY_FIELDS')
    setDraft({
      dictCode: String(raw.dictCode ?? '').trim(),
      version: String(raw.version ?? '').trim(),
      label: String(raw.label ?? raw.dictCode ?? '').trim(),
      kind,
      fields: parsedFields,
    })
    importOpen.value = false
    editorOpen.value = true
    ElMessage.success(t('已解析字典 JSON，请核对字段后发布。', 'Dictionary JSON parsed. Review and publish.'))
  } catch {
    if (requestContext === contextVersion) error.value = t('字典 JSON 格式无法识别，请参考标准字典模板。', 'Invalid dictionary JSON format.')
  }
}

async function publish() {
  checked.value = true
  if (!canSubmit.value) return
  const body = payload.value
  const content = serialized.value
  if (last?.body !== content) last = { body: content, key: crypto.randomUUID() }
  const requestContext = contextVersion
  busy.value = true
  error.value = ''
  try {
    const response = await api.json<Published>('/dictionaries', { method: 'POST', body, idempotencyKey: last.key })
    if (requestContext !== contextVersion) return
    if (response?.state !== 'published' || response.dictCode !== body.dictCode || response.version !== body.version) {
      error.value = t('发布回执与提交版本不一致，请核对请求记录。', 'The release receipt does not match the submitted version. Check the request trace.')
      return
    }
    receipt.value = response
    published.value = [body, ...published.value.filter(row => row.dictCode !== body.dictCode || row.version !== body.version)]
    selected.value = rowKey(body)
    ElMessage.success(t(`字典 ${response.dictCode} v${response.version} 已发布`, `Published ${response.dictCode} v${response.version}`))
  } catch (failure) {
    if (requestContext !== contextVersion) return
    error.value = failure instanceof PlatformError ? `${failure.code} · ${failure.status}`
      : t('字典发布未完成。', 'The dictionary could not be published.')
  } finally { if (requestContext === contextVersion) busy.value = false }
}
</script>

<template>
  <article class="case-page dictionary-page" data-testid="p04-page">
    <RoleActionGuard
      :required-roles="['project_admin']"
      action-label-zh="新建、导入或发布元数据字典"
      action-label-en="creating or publishing metadata dictionaries"
    />

    <div class="dict-layout">
      <ElCard shadow="never" v-loading="catalogLoading">
        <template #header>
          <div class="is3-card-head">
            <div class="case-row" style="gap: 8px;">
              <h2>{{ t('元数据字典管理表', 'Metadata dictionary catalog') }}</h2>
              <ElTag size="small" type="info" effect="plain">{{ total }}</ElTag>
            </div>
            <div class="case-row" style="gap: 8px;">
              <ElButton size="small" :disabled="busy || !canPublish" data-testid="p04-import-json"
                @click="importOpen = true">{{ t('导入字典 JSON', 'Import JSON') }}</ElButton>
              <ElButton type="primary" size="small" :disabled="busy || !canPublish" data-testid="p04-new"
                @click="openCreateDictionary">{{ t('+ 新建字典', '+ New dictionary') }}</ElButton>
            </div>
          </div>
        </template>

        <ElAlert v-if="catalogError" type="warning" :closable="false" data-testid="p04-catalog-error" style="margin-bottom: 10px;">
          <template #title>{{ t('字典目录未能读取。', 'Could not load the dictionary catalog.') }}</template>
          <ElButton link :disabled="catalogLoading || busy" @click="refreshCatalog()">{{ t('重试', 'Retry') }}</ElButton>
        </ElAlert>

        <div class="is3-toolbar">
          <div class="is3-toolbar-left">
            <ElInput
              v-model="query"
              clearable
              class="is3-list-search"
              data-testid="p04-search"
              :aria-label="t('查找字典', 'Find dictionaries')"
              :placeholder="t('搜索名称、编码或版本', 'Search name, code or version')"
            />
            <ElSelect v-model="kindFilter" style="width: 126px;" :aria-label="t('字典类型筛选', 'Filter by category')">
              <ElOption value="all" :label="t('全部类型', 'All types')" />
              <ElOption value="timeseries" :label="t('时序字典', 'Time series')" />
              <ElOption value="general" :label="t('通用属性', 'General')" />
            </ElSelect>
            <ElSelect v-model="order" style="width: 118px;" data-testid="p04-sort" :aria-label="t('字典排序', 'Dictionary sort order')">
              <ElOption value="ascending" :label="t('编码升序', 'Code asc')" />
              <ElOption value="descending" :label="t('编码降序', 'Code desc')" />
            </ElSelect>
          </div>
        </div>

        <ViewportTable
         :data="items"
          :row-key="rowKey"
          :current-row-key="selectedRow ? rowKey(selectedRow) : undefined"
          highlight-current-row
          fill
          class="dictionary-catalog" data-testid="p04-catalog"
          :empty-text="emptyText"
          @row-click="selectRow"
          @sort-change="sortBy">
          <ElTableColumn prop="dictCode" sortable="custom" :label="t('字典编码', 'Code')" min-width="126">
            <template #default="{ row }"><code>{{ row.dictCode }}</code></template>
          </ElTableColumn>
          <ElTableColumn prop="label" sortable="custom" :label="t('名称', 'Name')" min-width="120" show-overflow-tooltip>
            <template #default="{ row }">
              <strong data-is3-source-label>{{ row.label }}</strong>
            </template>
          </ElTableColumn>
          <ElTableColumn prop="kind" :label="t('类型', 'Type')" width="70">
            <template #default="{ row }">
              <ElTag size="small" effect="light" :type="row.kind === 'timeseries' ? 'primary' : 'info'">
                {{ row.kind === 'timeseries' ? t('时序', 'TS') : t('通用', 'General') }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('状态 / 版本', 'Status / Ver')" min-width="107">
            <template #default="{ row }">
              <ElTag size="small" type="success" effect="light">
                {{ t('已发布', 'Published') }} · v{{ row.version }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('字段', 'Fields')" width="62">
            <template #default="{ row }">{{ row.fields.length }}</template>
          </ElTableColumn>
          <ElTableColumn :label="t('操作', 'Actions')" :width="canPublish ? 148 : 76" fixed="right">
            <template #default="{ row }">
              <div class="dictionary-row-actions">
                <ElButton size="small" link type="primary" @click.stop="selectRow(row)">{{ t('查看', 'Inspect') }}</ElButton>
                <ElButton v-if="canPublish" size="small" link type="primary" :disabled="busy" data-testid="p04-copy" @click.stop="openCopyVersion(row)">
                  {{ t('新版本', 'New version') }}
                </ElButton>
              </div>
            </template>
          </ElTableColumn>
        </ViewportTable>

        <ElPagination
          v-model:current-page="page"
          v-model:page-size="pageSize"
          :total="total"
          :page-sizes="[10, 20, 50]"
          :pager-count="5"
          size="small"
          layout="total, sizes, prev, pager, next"
          class="is3-list-pagination"
        />
      </ElCard>

      <ElCard shadow="never" class="dict-detail-card">
        <template #header>
          <div class="is3-card-head">
            <h2>{{ t('字典结构详情', 'Dictionary details') }}</h2>
            <ElSegmented
              v-model="detailTab"
              size="small"
              :options="[
                { label: t('字段清单', 'Fields'), value: 'fields' },
                { label: 'Schema', value: 'schema' },
                { label: t('数据载荷', 'Payload'), value: 'payload' },
              ]"
            />
          </div>
        </template>

        <template v-if="selectedRow">
          <div class="case-row dictionary-selection">
            <strong data-is3-source-label>{{ selectedRow.label }}</strong>
            <code>{{ selectedRow.dictCode }}</code> · v{{ selectedRow.version }}
            <ElTag size="small" type="success">{{ t('已发布版本', 'Published') }}</ElTag>
          </div>

          <ViewportTable v-if="detailTab === 'fields'" :data="selectedRow.fields" size="small" class="dictionary-field-table">
            <ElTableColumn prop="code" :label="t('编码', 'Code')" min-width="78">
              <template #default="{ row }"><code>{{ row.code }}</code></template>
            </ElTableColumn>
            <ElTableColumn prop="name" :label="t('名称', 'Name')" min-width="74">
              <template #default="{ row }">{{ locale === 'en-US' ? row.nameEn || row.name : row.name }}{{ row.unit ? ` (${row.unit})` : '' }}</template>
            </ElTableColumn>
            <ElTableColumn prop="dataType" :label="t('类型', 'Type')" min-width="65">
              <template #default="{ row }"><code>{{ row.dataType }}</code></template>
            </ElTableColumn>
            <ElTableColumn :label="t('约束', 'Constraint')" min-width="72">
              <template #default="{ row }">{{ row.required ? t('必填', 'Required') : t('选填', 'Optional') }}</template>
            </ElTableColumn>
            <ElTableColumn prop="tag" :label="t('用途', 'Role')" min-width="83">
              <template #default="{ row }">
                <ElTag size="small" effect="light" :type="row.tag === 'attr' ? 'info' : 'success'">{{ row.tag }}</ElTag>
              </template>
            </ElTableColumn>
          </ViewportTable>

          <pre v-else class="dict-pre" tabindex="0">{{ JSON.stringify(detailTab === 'schema' ? buildSchema(selectedRow) : selectedRow, null, 2) }}</pre>
        </template>
        <ElEmpty v-else :image-size="48" :description="t('请选择左侧字典查看字段清单与 JSON Schema。', 'Select a dictionary to inspect fields and JSON Schema.')" />
      </ElCard>
    </div>

    <!-- 新建 / 编辑并发布字典弹窗 -->
    <ElDialog
      v-model="editorOpen"
      :title="t('新建 / 发布元数据字典版本', 'Create & Publish Dictionary Version')"
      width="min(920px, 95vw)"
      top="5vh"
      append-to-body
      data-testid="p04-editor-dialog"
    >
      <ElForm label-position="top" novalidate @submit.prevent="publish">
        <div class="dictionary-metadata">
          <ElFormItem :label="t('字典编码', 'Dictionary code')" required>
            <ElInput v-model.trim="draft.dictCode" :disabled="busy || !canPublish" required data-testid="p04-code" />
          </ElFormItem>
          <ElFormItem :label="t('版本', 'Version')" required>
            <ElInput v-model.trim="draft.version" :disabled="busy || !canPublish" required data-testid="p04-version" />
          </ElFormItem>
          <ElFormItem :label="t('名称', 'Name')" required>
            <ElInput v-model.trim="draft.label" :disabled="busy || !canPublish" required data-testid="p04-label" />
          </ElFormItem>
          <ElFormItem :label="t('字典类型', 'Dictionary type')">
            <ElSelect v-model="draft.kind" :disabled="busy || !canPublish">
              <ElOption value="timeseries" :label="t('时序', 'Time series')" />
              <ElOption value="general" :label="t('通用', 'General')" />
            </ElSelect>
          </ElFormItem>
        </div>

        <div v-if="draft.kind === 'timeseries'" class="ts-rule-bar">
          <ElTag v-for="rule in rules" :key="rule.tag" size="small" :type="rule.ready ? 'success' : 'warning'" effect="light">
            {{ rule.tag }} · {{ rule.ready ? t('通过', 'Valid') : t('待补齐', 'Required') }}
          </ElTag>
        </div>

        <ViewportTable :data="draft.fields" row-key="id">
          <ElTableColumn :label="t('字段编码', 'Code')" min-width="115">
            <template #default="{ row, $index }">
              <ElInput v-model.trim="row.code" :disabled="busy || !canPublish"
                :aria-label="`${t('字段编码', 'Code')} ${$index + 1}`"
                :aria-invalid="checked && (!row.code.trim() || duplicateCodes.has(row.code.trim()))" required />
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('字段名称', 'Display name')" min-width="120">
            <template #default="{ row, $index }">
              <ElInput v-model.trim="row.name" :disabled="busy || !canPublish"
                :aria-label="`${t('字段名称', 'Display name')} ${$index + 1}`"
                :aria-invalid="checked && !row.name.trim()" required />
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('数据类型', 'Data type')" min-width="112">
            <template #default="{ row, $index }">
              <ElSelect v-model="row.dataType" :disabled="busy || !canPublish" :data-testid="`p04-type-${$index}`"
                :aria-label="`${t('数据类型', 'Data type')} ${$index + 1}`"
                :aria-invalid="checked && timeTypeInvalid && row.tag === 'ts_time'">
                <ElOption v-for="type in dataTypes" :key="type" :value="type" :label="type" />
              </ElSelect>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('英文名称', 'English name')" min-width="120">
            <template #default="{ row, $index }">
              <ElInput v-model.trim="row.nameEn" :disabled="busy || !canPublish"
                :aria-label="`${t('英文名称', 'English name')} ${$index + 1}`" maxlength="160" />
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('约束', 'Constraint')" min-width="82">
            <template #default="{ row, $index }">
              <ElCheckbox v-model="row.required" :disabled="busy || !canPublish" :data-testid="`p04-required-${$index}`">
                {{ t('必填', 'Required') }}
              </ElCheckbox>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('字段用途', 'Operations Operator role')" min-width="165">
            <template #default="{ row, $index }">
              <ElSelect v-model="row.tag" :disabled="busy || !canPublish" :data-testid="`p04-tag-${$index}`"
                :aria-label="`${t('字段用途', 'Operations Operator role')} ${$index + 1}`">
                <ElOption v-for="tag in (['attr', ...labels] as const)" :key="tag" :value="tag" :label="`${labelFor(tag)} · ${tag}`" />
              </ElSelect>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('单位', 'Unit')" width="84">
            <template #default="{ row, $index }">
              <ElInput v-model.trim="row.unit" :disabled="busy || !canPublish" :aria-label="`${t('单位', 'Unit')} ${$index + 1}`" />
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('操作', 'Action')" width="70">
            <template #default="{ $index }">
              <ElButton link type="danger" :disabled="busy || !canPublish || draft.fields.length === 1"
                :aria-label="t(`移除第 ${$index + 1} 个草稿字段`, `Remove draft field ${$index + 1}`)"
                @click="draft.fields.splice($index, 1)">{{ t('移除', 'Remove') }}</ElButton>
            </template>
          </ElTableColumn>
        </ViewportTable>

        <div class="case-row" style="margin-top: 10px; justify-content: space-between;">
          <ElButton size="small" :disabled="busy || !canPublish" data-testid="p04-add-field" @click="addField">{{ t('+ 新增字段', '+ Add field') }}</ElButton>
          <ElButton size="small" data-testid="p04-check" :disabled="busy" @click="checked = true">{{ t('校验字段规则', 'Validate fields') }}</ElButton>
        </div>

        <div v-if="checked || error || receipt || stringTsFields.length || missingUnitFields.length" class="case-stack" style="margin-top: 10px;">
          <ElAlert v-if="stringTsFields.length" type="warning" :closable="false" data-testid="p04-string-ts-warn"
            :title="t(`非数值量值告警：${stringTsFields.join(', ')} 标记为 ts_field 但类型为 string，可能导致换算与计算异常。请改为 double/integer 或确认仅作文本留存。`,
              `Non-numeric ts_field warning: ${stringTsFields.join(', ')} uses string type. Change to double/integer or confirm text-only storage.`)" />
          <ElCheckbox v-if="stringTsFields.length" v-model="confirmStringTsField" data-testid="p04-confirm-string-ts">
            {{ t('我已确认上述字符型 ts_field 仅作原始文本留存（不参与数值计算）', 'Confirm string ts_field is raw text only (no numeric computation)') }}
          </ElCheckbox>
          <ElAlert v-if="missingUnitFields.length" type="warning" :closable="false" data-testid="p04-missing-unit-warn"
            :title="t(`缺失物理单位提示：${missingUnitFields.join(', ')} 未填写单位（将在数据浏览与驾驶舱标为「单位待核」）。`,
              `Missing unit hint: ${missingUnitFields.join(', ')} has no physical unit.`)" />
          <ElAlert v-if="checked && missing.length" type="error" :closable="false" data-testid="p04-missing"
            :title="`${t('缺少时序字段用途', 'Missing time series field roles')} · ${missing.join(', ')}`" />
          <ElAlert v-if="checked && timeTypeInvalid" type="error" :closable="false" data-testid="p04-time-invalid"
            :title="t('时序字典必须有且只有一个 timestamp 类型的 ts_time 字段。', 'A time series dictionary needs exactly one timestamp field tagged ts_time.')" />
          <ElAlert v-if="checked && duplicateCodes.size" type="error" :closable="false" data-testid="p04-duplicate"
            :title="t('字段编码须互不重复。', 'Field codes must be unique.')" />
          <ElAlert v-if="checked && (incompleteHeader || incompleteFields)" type="error" :closable="false" data-testid="p04-incomplete"
            :title="t('请补齐字典信息，以及各字段的编码与名称。', 'Complete the dictionary details and each field code and name.')" />
          <ElAlert v-if="error" type="error" :closable="false" data-testid="p04-error" :title="error" />
          <ElTag v-if="receipt" type="success" size="small" disable-transitions data-testid="p04-state">
            {{ receipt.dictCode }} · v{{ receipt.version }} · {{ t('已发布', 'Published') }}
          </ElTag>
        </div>
      </ElForm>
      <template #footer>
        <ElButton @click="editorOpen = false">{{ t('关闭', 'Close') }}</ElButton>
        <ElButton type="primary" :disabled="!canSubmit || (stringTsFields.length > 0 && !confirmStringTsField)" :loading="busy" data-testid="p04-publish" @click="publish">
          {{ t('发布字典版本', 'Publish dictionary version') }}
        </ElButton>
      </template>
    </ElDialog>

    <!-- 导入字典 JSON 对话框 -->
    <ElDialog
      v-model="importOpen"
      :title="t('导入元数据字典 JSON', 'Import Metadata Dictionary JSON')"
      width="min(560px, 94vw)"
      append-to-body
    >
      <div class="case-stack">
        <p class="case-caption">
          {{ t('下载标准常规/时序字典 JSON 模板并编辑后上传，系统将自动解析字段并打开校验发布窗口。',
            'Download a template, customize fields, and upload to validate before publishing.') }}
        </p>
        <DataTemplateBar category="dictionary" />
        <input ref="importInput" type="file" accept=".json,application/json" hidden :disabled="busy || !canPublish" @change="importDictionaryJson">
        <ElAlert v-if="error" type="error" :closable="false" :title="error" />
      </div>
      <template #footer>
        <ElButton @click="importOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :disabled="busy || !canPublish" data-testid="p04-import-pick" @click="importInput?.click()">
          {{ t('选择 JSON 文件并解析', 'Choose JSON file') }}
        </ElButton>
      </template>
    </ElDialog>
  </article>
</template>

<style scoped>
.dictionary-page { container-type: inline-size; }
.dict-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(340px, 1fr);
  gap: 14px;
  align-items: start;
}
.dict-layout > .el-card { min-width: 0; }
.dict-layout .case-row { min-width: 0; flex-wrap: wrap; }
.dict-layout .case-row > button { margin-inline: 0; }
.dictionary-catalog { --el-table-row-hover-bg-color: var(--panel-raised); --el-table-current-row-bg-color: var(--accent-soft); }
.dictionary-catalog :deep(.el-table__cell .cell) { padding-inline: 8px; }
.dictionary-catalog :deep(.el-table__cell code) { overflow-wrap: anywhere; }
.dictionary-row-actions { display: inline-flex; align-items: center; gap: 8px; white-space: nowrap; }
.dictionary-row-actions .el-button { margin-inline: 0; }
.dictionary-selection { margin-block-end: 8px; overflow-wrap: anywhere; }
.dictionary-field-table :deep(.el-table__cell .cell) { padding-inline: 7px; overflow-wrap: anywhere; word-break: normal; }
.dictionary-field-table :deep(.el-tag) { max-width: 100%; height: auto; white-space: normal; overflow-wrap: anywhere; }
.dict-pre { max-height: max(12rem, calc(100dvh - 15rem)); overflow: auto; font-size: 12px; }
.dictionary-metadata { display: grid; grid-template-columns: minmax(0, 1.2fr) minmax(70px, .5fr) minmax(0, 1.2fr) minmax(110px, .7fr); gap: 10px; }
.ts-rule-bar { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 10px; }
@container (max-width: 850px) { .dict-layout { grid-template-columns: minmax(0, 1fr); } }
@media (max-width: 720px) { .dictionary-metadata { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
