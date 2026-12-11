<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import ViewportTable from '../../components/ViewportTable.vue'
import DictionaryValueFields from '../../components/data/DictionaryValueFields.vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'

type Dataset = components['schemas']['R2BusinessDataset']
type DataRow = components['schemas']['R2BusinessDataRow']
type DataPage = components['schemas']['R2BusinessDataPage']
type Dictionary = components['schemas']['MetaDictionary']
type ImportResult = components['schemas']['R2BusinessDataImport']
type Scalar = string | number | boolean | null
type ListedObject = components['schemas']['ListedObject']
const props = defineProps<{ objects: ListedObject[] }>()
const { api, auth, locale, t } = useWorkbench()
const editable = computed(() => auth.session?.role === 'project_admin')
const datasets = ref<Dataset[]>([])
const choices = ref<Dictionary[]>([])
const selectedDataset = ref('')
const selectedObject = ref('')
const page = ref(1)
const pageSize = ref(20)
const term = ref('')
const result = ref<DataPage>()
const refresh = ref(0)
const loading = ref(false)
const pending = ref(false)
const problem = ref('')
const dialogProblem = ref('')
const editing = ref<DataRow | 'new'>()
const values = ref<Record<string, Scalar>>({})
const datasetOpen = ref(false)
const importOpen = ref(false)
const file = ref<File>()
const preview = ref<ImportResult>()
const catalogOpen = reactive({ datasetId: '', label: '', labelEn: '', dictionary: '' })
const dictionaryKey = (dictionary: Dictionary) => JSON.stringify([String(dictionary.dictCode), String(dictionary.version)])
const selectedDictionary = computed(() => choices.value.find(item => dictionaryKey(item) === catalogOpen.dictionary))
const fields = computed(() => result.value?.dictionary.fields ?? [])
const objectId = computed(() => String(selectedObject.value))
const datasetId = computed(() => String(selectedDataset.value))
const hasContext = computed(() => Boolean(datasetId.value && objectId.value))
const safeFormat = computed(() => file.value?.name.toLowerCase().endsWith('.xlsx') ? 'xlsx' : 'csv')
const offset = computed(() => (page.value - 1) * pageSize.value)

function errorText(failure: unknown) {
  if (failure instanceof PlatformError) {
    if (failure.code === 'VERSION_CONFLICT') return t('记录已变更，请刷新后重试。', 'The record changed. Refresh and try again.')
    if (failure.fields.length) return t('请核对字段 ', 'Review fields ') + failure.fields.join('、')
    return locale.value === 'zh-CN' ? failure.message : t('请求未完成。', 'The request could not be completed.')
  }
  return t('暂无法读取或保存业务数据。', 'Business data is temporarily unavailable.')
}

async function loadDatasets() {
  datasets.value = await api.json<Dataset[]>('/business-datasets')
  if (!datasets.value.some(item => String(item.datasetId) === datasetId.value)) {
    selectedDataset.value = String(datasets.value[0]?.datasetId ?? '')
  }
}

onMounted(async () => {
  try { await loadDatasets() }
  catch (failure) { problem.value = errorText(failure) }
})

watch(() => props.objects, items => {
  if (!items.some(item => String(item.objectId) === objectId.value))
    selectedObject.value = String(items[0]?.objectId ?? '')
}, { immediate: true })

watch([datasetId, objectId], () => {
  page.value = 1
  result.value = undefined
  editing.value = undefined
  importOpen.value = false
  dialogProblem.value = ''
}, { flush: 'sync' })
watch([term, pageSize], () => { page.value = 1 }, { flush: 'sync' })
watch([datasetId, objectId, term, offset, pageSize, refresh], async ([dataset, object, q, start, limit], _, cleanup) => {
  const controller = new AbortController()
  cleanup(() => controller.abort())
  if (!dataset || !object) return
  loading.value = true
  problem.value = ''
  try {
    const incoming = await api.json<DataPage>('/business-datasets/{datasetId}/rows', {
      params: { datasetId: dataset }, query: { objectId: object, q, offset: start, limit }, signal: controller.signal,
    })
    if (!controller.signal.aborted) {
      result.value = incoming
      if (start >= incoming.total && page.value > 1) page.value = Math.max(1, Math.ceil(incoming.total / limit))
    }
  } catch (failure) {
    if (!controller.signal.aborted) problem.value = errorText(failure)
  } finally {
    if (!controller.signal.aborted) loading.value = false
  }
}, { immediate: true })

async function openDataset() {
  Object.assign(catalogOpen, { datasetId: '', label: '', labelEn: '', dictionary: '' })
  dialogProblem.value = ''
  datasetOpen.value = true
  try { choices.value = await api.json<Dictionary[]>('/dictionaries') }
  catch (failure) { dialogProblem.value = errorText(failure) }
}

async function createDataset() {
  const dictionary = selectedDictionary.value
  if (!dictionary || !editable.value || pending.value) return
  pending.value = true
  dialogProblem.value = ''
  try {
    const created = await api.json<Dataset>('/business-datasets', { method: 'POST', body: {
      datasetId: catalogOpen.datasetId, label: catalogOpen.label, labelEn: catalogOpen.labelEn || undefined,
      dictCode: dictionary.dictCode, dictVersion: dictionary.version,
    } })
    await loadDatasets()
    selectedDataset.value = String(created.datasetId)
    datasetOpen.value = false
    ElMessage.success(t('数据集已登记', 'Dataset created'))
  } catch (failure) { dialogProblem.value = errorText(failure) }
  finally { pending.value = false }
}

function edit(row?: DataRow) {
  values.value = { ...row?.values } as Record<string, Scalar>
  editing.value = row ?? 'new'
  dialogProblem.value = ''
}

async function save() {
  const draft = editing.value
  if (!draft || !editable.value || pending.value) return
  const missing = fields.value.filter(field => field.required &&
    (values.value[field.code] == null || (typeof values.value[field.code] === 'string' && !String(values.value[field.code]).trim())))
  if (missing.length) {
    dialogProblem.value = t('请填写必填字段 ', 'Complete required fields ') + missing.map(field => field.name).join('、')
    return
  }
  pending.value = true
  dialogProblem.value = ''
  const body = { objectId: objectId.value, values: values.value }
  try {
    if (draft === 'new') await api.json('/business-datasets/{datasetId}/rows', {
      method: 'POST', params: { datasetId: datasetId.value }, body,
    })
    else await api.json('/business-datasets/{datasetId}/rows/{rowId}', {
      method: 'PUT', params: { datasetId: datasetId.value, rowId: String(draft.rowId) },
      body: { ...body, expectedRevision: draft.revision },
    })
    editing.value = undefined
    refresh.value++
    ElMessage.success(t('业务记录已保存', 'Record saved'))
  } catch (failure) { dialogProblem.value = errorText(failure) }
  finally { pending.value = false }
}

async function remove(row: DataRow) {
  if (!editable.value || pending.value) return
  const context = { datasetId: datasetId.value, objectId: objectId.value }
  try { await ElMessageBox.confirm(t('确认删除这条业务记录？', 'Delete this business record?'), t('删除记录', 'Delete record')) }
  catch { return }
  if (context.datasetId !== datasetId.value || context.objectId !== objectId.value) return
  try {
    pending.value = true
    await api.json('/business-datasets/{datasetId}/rows/{rowId}', {
      method: 'DELETE', params: { datasetId: context.datasetId, rowId: String(row.rowId) },
      query: { objectId: context.objectId, expectedRevision: row.revision },
    })
    refresh.value++
    ElMessage.success(t('业务记录已删除', 'Record deleted'))
  } catch (failure) { problem.value = errorText(failure) }
  finally { pending.value = false }
}

function selectFile(event: Event) {
  file.value = (event.target as HTMLInputElement).files?.[0]
  preview.value = undefined
  dialogProblem.value = ''
}

function openImport() {
  file.value = undefined
  preview.value = undefined
  dialogProblem.value = ''
  importOpen.value = true
}

async function upload(dryRun: boolean) {
  if (!file.value || !editable.value || pending.value) return
  if (!/\.(csv|xlsx)$/i.test(file.value.name)) {
    dialogProblem.value = t('请选择 CSV 或 XLSX 文件。', 'Select a CSV or XLSX file.')
    return
  }
  pending.value = true
  dialogProblem.value = ''
  try {
    const report = await api.json<ImportResult>('/business-datasets/{datasetId}/imports', {
      method: 'POST', params: { datasetId: datasetId.value }, binary: file.value,
      query: { objectId: objectId.value, format: safeFormat.value, dryRun, expectedSha256: dryRun ? undefined : preview.value?.sha256 },
    })
    preview.value = report
    if (!dryRun) {
      importOpen.value = false
      refresh.value++
      ElMessage.success(t('记录已导入 · ', 'Records imported · ') + report.importedRows)
    }
  } catch (failure) { dialogProblem.value = errorText(failure) }
  finally { pending.value = false }
}

async function exportCsv() {
  const dataset = datasetId.value
  try {
    const data = await api.blob('/business-datasets/{datasetId}/export', {
      params: { datasetId: dataset }, query: { objectId: objectId.value, q: term.value },
    })
    const url = URL.createObjectURL(data)
    const link = document.createElement('a')
    link.href = url
    link.download = dataset + '.csv'
    link.click()
    window.setTimeout(() => URL.revokeObjectURL(url), 0)
  } catch (failure) { problem.value = errorText(failure) }
}

function cell(value: unknown) {
  if (value == null) return '—'
  return typeof value === 'boolean' ? (value ? t('是', 'Yes') : t('否', 'No')) : String(value)
}
</script>

<template>
  <ElCard shadow="never" data-testid="p06-business-panel">
    <template #header>
      <div class="is3-card-head">
        <h2>{{ t('业务数据', 'Business data') }}</h2>
        <ElButton v-if="editable" size="small" data-testid="p06-business-create" @click="openDataset">
          {{ t('登记数据集', 'Register dataset') }}
        </ElButton>
      </div>
    </template>
    <div class="case-row business-controls">
      <ElSelect v-model="selectedDataset" filterable data-testid="p06-business-dataset"
        :aria-label="t('数据集', 'Dataset')" :placeholder="t('选择数据集', 'Select dataset')">
        <ElOption v-for="item in datasets" :key="String(item.datasetId)" :value="String(item.datasetId)"
          :label="t(item.label, item.labelEn || item.label)" />
      </ElSelect>
      <ElSelect v-model="selectedObject" filterable data-testid="p06-business-object"
        :aria-label="t('工程对象', 'Engineering object')" :placeholder="t('选择对象', 'Select object')">
        <ElOption v-for="item in objects" :key="String(item.objectId)" :value="String(item.objectId)"
          :label="item.name + ' · ' + item.objectId" />
      </ElSelect>
      <ElInput v-model="term" clearable maxlength="160" data-testid="p06-business-query"
        :aria-label="t('筛选业务记录', 'Filter records')" :placeholder="t('搜索记录内容', 'Search record values')" />
      <div class="case-row">
        <ElButton v-if="editable" type="primary" :disabled="!result || pending" data-testid="p06-business-new-row" @click="edit()">{{ t('新增记录', 'Add record') }}</ElButton>
        <ElButton v-if="editable" :disabled="!hasContext || pending" data-testid="p06-business-open-import" @click="openImport">{{ t('导入 CSV / Excel', 'Import CSV / Excel') }}</ElButton>
        <ElButton :disabled="!hasContext" data-testid="p06-business-export" @click="exportCsv">{{ t('导出 CSV', 'Export CSV') }}</ElButton>
      </div>
    </div>
    <ElAlert v-if="problem" :title="problem" type="error" :closable="false" />
    <ElEmpty v-if="!hasContext" :image-size="45"
      :description="datasets.length ? t('请选择工程对象。', 'Select an engineering object.') : t('工程尚未登记业务数据集。', 'This project has no registered business dataset.')" />
    <template v-else>
      <p v-if="result" class="case-caption">{{ result.dictionary.label }} · {{ result.dictionary.dictCode }} · v{{ result.dictionary.version }}</p>
      <ViewportTable v-loading="loading" :data="result?.items ?? []" row-key="rowId" data-testid="p06-business-rows" size="small"
        :empty-text="t('所选对象没有匹配的记录。', 'No matching records for the selected object.')">
        <ElTableColumn v-for="field in fields" :key="field.code" min-width="120"
          :label="t(field.name, field.nameEn || field.name) + (field.unit ? ' (' + field.unit + ')' : '')">
          <template #default="{ row }">{{ cell(row.values[field.code]) }}</template>
        </ElTableColumn>
        <ElTableColumn v-if="editable" :label="t('操作', 'Actions')" min-width="130">
          <template #default="{ row }">
            <ElButton type="primary" link :disabled="pending" @click="edit(row)">{{ t('编辑', 'Edit') }}</ElButton>
            <ElButton type="danger" link :disabled="pending" @click="remove(row)">{{ t('删除', 'Delete') }}</ElButton>
          </template>
        </ElTableColumn>
      </ViewportTable>
      <ElPagination v-model:current-page="page" v-model:page-size="pageSize" :page-sizes="[10,20,50,100]"
        :total="result?.total ?? 0" layout="total, sizes, prev, pager, next" class="is3-list-pagination" />
    </template>

    <ElDialog v-model="datasetOpen" :title="t('登记数据集', 'Register dataset')" width="min(540px, 95vw)" append-to-body>
      <ElAlert v-if="dialogProblem" :title="dialogProblem" type="error" :closable="false" />
      <ElForm label-position="top" @submit.prevent="createDataset">
        <ElFormItem :label="t('数据集编号', 'Dataset ID')" required><ElInput v-model.trim="catalogOpen.datasetId" maxlength="64" data-testid="p06-business-dataset-id" /></ElFormItem>
        <ElFormItem :label="t('数据集名称', 'Dataset name')" required><ElInput v-model.trim="catalogOpen.label" maxlength="160" data-testid="p06-business-dataset-label" /></ElFormItem>
        <ElFormItem :label="t('英文名称', 'English name')"><ElInput v-model.trim="catalogOpen.labelEn" maxlength="160" /></ElFormItem>
        <ElFormItem :label="t('约束字典版本', 'Dictionary version')" required>
          <ElSelect v-model="catalogOpen.dictionary" filterable data-testid="p06-business-dataset-dictionary">
            <ElOption v-for="dictionary in choices" :key="dictionaryKey(dictionary)" :value="dictionaryKey(dictionary)"
              :label="dictionary.label + ' · ' + dictionary.dictCode + ' · v' + dictionary.version" />
          </ElSelect>
        </ElFormItem>
        <ElButton native-type="submit" type="primary" :disabled="!catalogOpen.datasetId || !catalogOpen.label || !selectedDictionary || pending"
          data-testid="p06-business-dataset-save">{{ t('保存数据集', 'Save dataset') }}</ElButton>
      </ElForm>
    </ElDialog>
    <ElDialog :model-value="!!editing" :title="t('业务记录', 'Business record')" width="min(580px, 95vw)"
      append-to-body @update:model-value="(open: boolean) => { if (!open) editing = undefined }">
      <ElAlert v-if="dialogProblem" :title="dialogProblem" type="error" :closable="false" />
      <ElForm label-position="top" @submit.prevent="save">
        <DictionaryValueFields v-model="values" :fields="fields" :locale="locale" :disabled="pending" />
        <ElButton type="primary" native-type="submit" :disabled="pending" data-testid="p06-business-save-row">{{ t('保存记录', 'Save record') }}</ElButton>
      </ElForm>
    </ElDialog>
    <ElDialog v-model="importOpen" :title="t('业务数据导入', 'Import business data')" width="min(640px, 95vw)" append-to-body>
      <p class="case-caption">{{ t('首行填写字典字段代码。先预检，再确认入库。最多 1,000 条或 2 MiB。', 'Use dictionary field codes for the header. Preview before importing. Up to 1,000 rows or 2 MiB.') }}</p>
      <input type="file" accept=".csv,.xlsx" :disabled="pending" data-testid="p06-business-import-file" @change="selectFile" />
      <ElAlert v-if="dialogProblem" :title="dialogProblem" type="error" :closable="false" />
      <template v-if="preview">
        <p class="case-caption" role="status">{{ t('通过校验', 'Valid rows') }} {{ preview.validRows }} · {{ t('有问题', 'Issues') }} {{ preview.issues.length }}</p>
        <ul v-if="preview.issues.length" class="business-import-issues">
          <li v-for="issue in preview.issues" :key="issue.rowNumber">
            {{ t('第', 'Row ') }}{{ issue.rowNumber }}{{ t('行', '') }} · {{ issue.fields.join('、') || issue.message }}
          </li>
        </ul>
      </template>
      <template #footer>
        <ElButton :disabled="!file || pending" data-testid="p06-business-import-preview" @click="upload(true)">{{ t('预检文件', 'Preview file') }}</ElButton>
        <ElButton type="primary" :disabled="!preview?.validRows || !!preview.issues.length || pending"
          data-testid="p06-business-import-confirm" @click="upload(false)">{{ t('确认入库', 'Import records') }}</ElButton>
      </template>
    </ElDialog>
  </ElCard>
</template>

<style scoped>
.business-controls { margin-bottom: 10px; gap: 8px; flex-wrap: wrap; }
.business-controls :is(.el-input, .el-select) { width: min(100%, 220px); }
.business-import-issues { max-height: 230px; overflow: auto; padding-inline-start: 22px; }
</style>
