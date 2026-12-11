<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElAlert, ElButton, ElCard, ElDialog, ElForm, ElFormItem, ElInput, ElOption, ElSelect, ElTable, ElTableColumn, ElUpload } from 'element-plus'
import type { UploadFile } from 'element-plus'
import type { EChartsOption } from 'echarts'
import { PlatformError } from '../../api/platformClient'
import WorkChart from '../../components/WorkChart.vue'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { ListedObject } from '../projects/projectCatalog'

type Row = components['schemas']['MonitoringSeriesRow']
type Page = components['schemas']['MonitoringSeriesPage']
type History = components['schemas']['MonitoringHistoryResult']
type Resolution = 'auto' | Page['resolution']

const props = defineProps<{ points: ListedObject[]; initialPoint?: string; initialFrom?: string; initialTo?: string }>()
const emit = defineEmits<{ changed: [] }>()
const { api, auth, sessionKey, t } = useWorkbench()
const from = ref(localTime(props.initialFrom, -3600000))
const to = ref(localTime(props.initialTo, 0))
const selectedPoint = ref(props.initialPoint || '')
const resolution = ref<Resolution>('auto')
const offset = ref(0)
const pageSize = 100
const result = ref<Page>()
const outstanding = ref(false)
const error = ref('')
const status = ref('')
const selectedRow = ref<Row>()
const correction = ref(false)
const reason = ref('')
const file = ref<UploadFile['raw']>()
const fileRevision = ref(0)
const importPreview = ref<History>()
const canImport = computed(() => auth.session?.role === 'project_admin' || auth.session?.role === 'iot_engineer')
const canCorrect = computed(() => canImport.value || auth.session?.role === 'operator')
const resolutions = computed(() => [
  ['auto', t('自动', 'Automatic')], ['raw', t('原始观测', 'Raw samples')], ['minute', t('分钟', 'Minute')],
  ['hour', t('小时', 'Hour')], ['day', t('日', 'Day')],
] as const)

const chart = computed<EChartsOption>(() => {
  const channels = new Map<string, [number, number | null][]>()
  for (const row of result.value?.items ?? []) {
    if (row.manuallyExcluded) continue
    const key = row.deviceId + ' / ' + row.channel + ' · ' + row.unit
    if (!channels.has(key)) channels.set(key, [])
    channels.get(key)!.push([Date.parse(row.sampledAt), row.mean ?? row.value ?? null])
  }
  return { animation: false, legend: { show: channels.size > 1 }, tooltip: { trigger: 'axis' }, grid: { left: 66, right: 30 },
    xAxis: { type: 'time' }, yAxis: { type: 'value', scale: true },
    series: [...channels].map(([name, data]) => ({ type: 'line', name, data, showSymbol: false })) }
})
let request: AbortController | undefined
watch(sessionKey, () => {
  request?.abort(); result.value = undefined; file.value = undefined; fileRevision.value++; importPreview.value = undefined
  correction.value = false; error.value = ''; status.value = ''; offset.value = 0
})
watch(() => props.points, points => {
  if (!points.some(item => String(item.objectId) === String(selectedPoint.value))) selectedPoint.value = String(points[0]?.objectId ?? '')
}, { immediate: true })
watch(selectedPoint, () => { result.value = undefined; offset.value = 0; importPreview.value = undefined })

function localTime(value: string | undefined, delta: number) {
  const parsed = value ? Date.parse(value) : NaN
  const date = new Date(Number.isFinite(parsed) ? parsed : Date.now() + delta)
  const wallTime = new Date(date.getTime() - date.getTimezoneOffset() * 60000)
  return wallTime.toISOString().slice(0, 16)
}
function params() {
  const a = new Date(from.value)
  const b = new Date(to.value)
  if (!selectedPoint.value || Number.isNaN(a.getTime()) || Number.isNaN(b.getTime()) || a >= b) {
    throw new Error(t('请选择测点与有效的起止时间。', 'Choose a point and an increasing time range.'))
  }
  return { pointId: selectedPoint.value, from: a.toISOString(), to: b.toISOString(), resolution: resolution.value }
}

async function load(start = 0) {
  request?.abort()
  const controller = new AbortController()
  request = controller
  error.value = ''; outstanding.value = true
  try {
    const values = params()
    const data = await api.json<Page>('/monitoring/series', {
      query: { ...values, offset: start, limit: pageSize, includeExcluded: values.resolution === 'raw' }, signal: controller.signal,
    })
    if (!controller.signal.aborted) { result.value = data; offset.value = start }
  } catch (failure) {
    if (!controller.signal.aborted) error.value = failure instanceof Error ? failure.message : t('读取失败。', 'Read failed.')
  } finally {
    if (!controller.signal.aborted) outstanding.value = false
  }
}

async function download(format: 'csv' | 'xlsx') {
  try {
    error.value = ''
    const blob = await api.blob('/monitoring/series/export', { query: { ...params(), format } })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.download = 'observations.' + format
    link.href = url
    link.click()
    setTimeout(() => URL.revokeObjectURL(url), 0)
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : t('导出失败。', 'Export failed.')
  }
}

function edit(row: Row) {
  selectedRow.value = row
  error.value = ''; reason.value = ''; correction.value = true
}
async function saveCorrection() {
  const row = selectedRow.value
  if (!row || row.sequence == null || !reason.value.trim()) return
  outstanding.value = true; error.value = ''
  try {
    await api.json<void>('/monitoring/series/quality', { method: 'PUT', body: {
      pointId: selectedPoint.value, deviceId: row.deviceId, channel: row.channel, sampledAt: row.sampledAt,
      sequence: row.sequence, expectedRevision: row.correctionRevision, excluded: !row.manuallyExcluded, reason: reason.value,
    } })
    correction.value = false
    status.value = row.manuallyExcluded ? t('观测已恢复。', 'Sample restored.') : t('已记录原因并剔除毛刺。', 'Spike excluded with reason.')
    emit('changed')
    await load(offset.value)
  } catch (failure) {
    error.value = failure instanceof Error ? failure.message : t('质量修订失败。', 'Correction failed.')
  } finally {
    outstanding.value = false
  }
}

function chooseFile(upload: UploadFile) {
  file.value = upload.raw
  importPreview.value = undefined
}
async function importHistory(dryRun: boolean) {
  if (!file.value || !selectedPoint.value) return
  if (!dryRun && (!importPreview.value || importPreview.value.issues.length)) return
  outstanding.value = true; error.value = ''; status.value = ''
  try {
    const data = await api.json<History>('/monitoring/series/imports', {
      method: 'POST', binary: file.value, query: { pointId: selectedPoint.value, dryRun,
        expectedSha256: dryRun ? undefined : importPreview.value?.sha256 },
    })
    if (dryRun) { importPreview.value = data; return }
    status.value = t(`已补录 ${data.accepted} 条，重复 ${data.duplicates} 条。`, `Imported ${data.accepted}; ${data.duplicates} duplicates.`)
    file.value = undefined; fileRevision.value++; importPreview.value = undefined
    emit('changed')
    await load()
  } catch (failure) {
    error.value = failure instanceof PlatformError ? failure.message : t('CSV 导入失败。', 'CSV import failed.')
  } finally {
    outstanding.value = false
  }
}
</script>

<template>
  <div class="series-grid">
    <ElCard shadow="never">
      <template #header>
        <div class="series-heading">
          <h2>{{ t('时序数据', 'Time series') }}</h2>
          <div>
            <ElButton size="small" :disabled="!selectedPoint" data-testid="r3-export-csv" @click="download('csv')">{{ t('导出 CSV', 'Export CSV') }}</ElButton>
            <ElButton size="small" :disabled="!selectedPoint" data-testid="r3-export-xlsx" @click="download('xlsx')">{{ t('导出 Excel', 'Export Excel') }}</ElButton>
          </div>
        </div>
      </template>
      <ElAlert v-if="error && !correction" type="error" :title="error" :closable="false" />
      <p v-if="status" role="status" data-testid="r3-series-status">{{ status }}</p>
      <ElForm class="series-form" label-position="top" @submit.prevent="load()">
        <ElFormItem :label="t('测点', 'Point')">
          <ElSelect v-model="selectedPoint" filterable data-testid="r3-series-point">
            <ElOption v-for="point in points" :key="String(point.objectId)" :value="String(point.objectId)" :label="point.name + ' · ' + point.objectId" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('聚合粒度', 'Resolution')">
          <ElSelect v-model="resolution" data-testid="r3-series-resolution">
            <ElOption v-for="[id, label] in resolutions" :key="id" :value="id" :label="label" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('起始时间', 'From')"><ElInput v-model="from" type="datetime-local" data-testid="r3-series-from" /></ElFormItem>
        <ElFormItem :label="t('结束时间', 'To')"><ElInput v-model="to" type="datetime-local" data-testid="r3-series-to" /></ElFormItem>
        <ElButton native-type="submit" type="primary" :disabled="!selectedPoint" :loading="outstanding" data-testid="r3-series-query">{{ t('读取数据', 'Load observations') }}</ElButton>
      </ElForm>
      <template v-if="result">
        <WorkChart v-if="result.items.length" :option="chart" class="series-chart" :label="t('时序观测图', 'Observation chart')" />
        <ElTable :data="result.items" :empty-text="t('时段内没有观测。', 'No samples in this range.')" data-testid="r3-series-table">
          <ElTableColumn prop="sampledAt" :label="t('观测时间', 'Sample time')" min-width="175" />
          <ElTableColumn :label="t('通道', 'Channel')" min-width="120"><template #default="{ row }">{{ row.deviceId }} / {{ row.channel }}</template></ElTableColumn>
          <ElTableColumn v-if="result.resolution === 'raw'" prop="value" :label="t('数值', 'Value')" width="82" />
          <template v-else>
            <ElTableColumn prop="mean" :label="t('均值', 'Mean')" width="90" />
            <ElTableColumn prop="min" :label="t('最小值', 'Min')" width="88" />
            <ElTableColumn prop="max" :label="t('最大值', 'Max')" width="88" />
            <ElTableColumn prop="count" :label="t('样本数', 'Count')" width="82" />
          </template>
          <ElTableColumn prop="unit" :label="t('单位', 'Unit')" width="70" />
          <ElTableColumn v-if="result.resolution === 'raw'" :label="t('质量', 'Quality')" min-width="115">
            <template #default="{ row }">
              <span v-if="row.manuallyExcluded" :title="row.correctionReason">{{ t('已剔除毛刺', 'Excluded spike') }}</span>
              <span v-else>{{ row.quality === 'missing' ? t('缺测', 'Missing') : row.quality === 'late' ? t('迟到', 'Late') : t('有效', 'Valid') }}</span>
            </template>
          </ElTableColumn>
          <ElTableColumn v-if="result.resolution === 'raw' && canCorrect" :label="t('操作', 'Actions')" width="126">
            <template #default="{ row }"><ElButton text type="primary" @click="edit(row as Row)">{{ row.manuallyExcluded ? t('恢复观测', 'Restore sample') : t('标记毛刺', 'Mark spike') }}</ElButton></template>
          </ElTableColumn>
        </ElTable>
        <div v-if="offset || result.items.length >= pageSize" class="series-pagination">
          <ElButton :disabled="!offset || outstanding" @click="load(offset - pageSize)">{{ t('上一页', 'Previous') }}</ElButton>
          <ElButton :disabled="result.items.length < pageSize || outstanding" @click="load(offset + pageSize)">{{ t('下一页', 'Next') }}</ElButton>
        </div>
      </template>
    </ElCard>

    <ElCard v-if="canImport" shadow="never" class="series-import">
      <template #header><h2>{{ t('历史 CSV 补录', 'Historical CSV import') }}</h2></template>
      <p><code>sampledAt, deviceId, channel, seq, payload</code></p>
      <ElUpload :key="fileRevision" accept=".csv,text/csv" :auto-upload="false" :show-file-list="false" :on-change="chooseFile">
        <ElButton size="small" data-testid="r3-history-choose">{{ t('选择 CSV', 'Choose CSV') }}</ElButton>
      </ElUpload>
      <p v-if="file">{{ file.name }}</p>
      <div class="series-pagination">
        <ElButton size="small" :disabled="!file || !selectedPoint || outstanding" data-testid="r3-history-preview" @click="importHistory(true)">{{ t('预检', 'Preview') }}</ElButton>
        <ElButton size="small" type="primary" :disabled="!importPreview || !!importPreview.issues.length || outstanding" data-testid="r3-history-commit" @click="importHistory(false)">{{ t('确认补录', 'Import history') }}</ElButton>
      </div>
      <div v-if="importPreview" role="status" data-testid="r3-history-result">
        <p>{{ t('有效', 'Valid') }} {{ importPreview.accepted }} · {{ t('重复', 'Duplicates') }} {{ importPreview.duplicates }}</p>
        <ul v-if="importPreview.issues.length"><li v-for="issue in importPreview.issues" :key="issue.line">{{ issue.line }} · {{ issue.message }}</li></ul>
      </div>
    </ElCard>
  </div>
  <ElDialog v-model="correction" append-to-body :title="t('观测质量修订', 'Observation correction')" width="min(94vw, 480px)">
    <ElAlert v-if="error" type="error" :title="error" :closable="false" />
    <p>{{ selectedRow?.sampledAt }} · {{ selectedRow?.value }} {{ selectedRow?.unit }}</p>
    <ElForm label-position="top" @submit.prevent="saveCorrection">
      <ElFormItem :label="t('修订原因', 'Correction reason')" required>
        <ElInput v-model="reason" maxlength="500" type="textarea" data-testid="r3-correction-reason" />
      </ElFormItem>
    </ElForm>
    <template #footer>
      <ElButton @click="correction = false">{{ t('取消', 'Cancel') }}</ElButton>
      <ElButton type="primary" :disabled="!reason.trim()" :loading="outstanding" data-testid="r3-correction-save" @click="saveCorrection">
        {{ selectedRow?.manuallyExcluded ? t('恢复观测', 'Restore sample') : t('标记并剔除', 'Mark and exclude') }}
      </ElButton>
    </template>
  </ElDialog>
</template>

<style scoped>
.series-grid { display:grid; grid-template-columns:minmax(0, 1fr) minmax(235px, .32fr); gap:.75rem; align-items:start; }
.series-heading,.series-pagination { display:flex; flex-wrap:wrap; align-items:center; gap:.5rem; }
.series-heading { justify-content:space-between; }
.series-grid h2 { font-size:1.04rem; margin:0; }
.series-form { display:grid; grid-template-columns:repeat(2,minmax(0,1fr)); gap:0 .7rem; margin-bottom:.65rem; }
.series-form .el-button { justify-self:start; }
.series-chart { height:220px; }
.series-pagination { margin-top:.65rem; }
.series-import ul { padding-inline-start:1rem; font-size:.85rem; max-height:200px; overflow:auto; }
@media(max-width:930px) { .series-grid { grid-template-columns:1fr; } }
</style>
