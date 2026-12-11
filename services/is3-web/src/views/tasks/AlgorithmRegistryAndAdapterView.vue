<script setup lang="ts">
import ProductionComputePanel from './ProductionComputePanel.vue'
import ViewportTable from '../../components/ViewportTable.vue'
import ManifestFilesTable from '../../components/ManifestFilesTable.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import PipelineFlowStrip from '../../components/PipelineFlowStrip.vue'
import { computed, onMounted, ref, watch } from 'vue'
import { useClientList } from '../../workbench/useClientList'
import type { components } from '../../generated/platform.openapi'
import { useAnalysisWorkflow, type Manifest, type Sample, type State } from './analysisWorkflow'

type Service = components['schemas']['Service']
const { api, project, t, perform, busy, error, signal, start, finish, collect, manifest, sample } = useAnalysisWorkflow()
const catalog = ref<Service[]>([])
const filter = ref('')
const selection = ref<Service>()
const selected = computed(() => catalog.value.find(entry => matchesSelection(entry)))
const shown = computed(() => filter.value ? catalog.value.filter(item => item.serviceId === filter.value) : catalog.value)
const state = ref<State>()
const details = ref<Manifest>()
const values = ref<Sample[]>([])
const kinds = computed(() => [...new Set(catalog.value.map(item => item.serviceId))])
function label(entry: Service) {
  const zh = entry.nameZh?.trim()
  const en = entry.nameEn?.trim()
  return t(zh || en || entry.serviceId, en || zh || entry.serviceId)
}
function filterLabel(id: string) {
  const names = new Set(catalog.value.filter(item => item.serviceId === id).map(label))
  return names.size === 1 ? names.values().next().value ?? id : id
}
function modeLabel(mode: Service['mode']) {
  if (mode === 'fixture') return t('内置基准算子', 'Sandbox fixture')
  if (mode === 'private') return t('专业实服', 'Professional service')
  return t('插件服务', 'Plugin service')
}
function readinessStatus(entry?: Service): 'ready' | 'catalog_only' | 'offline' {
  return entry?.runtimeStatus ?? 'ready'
}
function readinessLabel(status: 'ready' | 'catalog_only' | 'offline') {
  if (status === 'catalog_only') return t('仅目录登记（无镜像）', 'Catalog only')
  if (status === 'offline') return t('实服离线', 'Offline')
  return t('已就绪', 'Ready')
}
function readinessTagType(status: 'ready' | 'catalog_only' | 'offline'): 'success' | 'warning' | 'danger' {
  if (status === 'catalog_only') return 'warning'
  if (status === 'offline') return 'danger'
  return 'success'
}
const { query, page, pageSize, items, total, sortBy } = useClientList(shown, {
  text: row => [row.serviceId, row.serviceVersion, row.nameZh, row.nameEn,
    modeLabel(row.mode), ...row.requiredInputs],
  sortFields: {
    serviceId: row => row.serviceId,
    name: label,
    serviceVersion: row => row.serviceVersion,
  },
})
watch(filter, () => { page.value = 1 }, { flush: 'sync' })
function matchesSelection(entry: Service) {
  return entry.serviceId === selection.value?.serviceId && entry.serviceVersion === selection.value.serviceVersion
}
function serviceRowClass({ row }: { row: Service }) {
  return matchesSelection(row) ? 'selected-service' : ''
}
function choose(entry: Service) { selection.value = entry; state.value = undefined; details.value = undefined; values.value = [] }
const trial = computed(() => {
  const entry = selected.value
  if (!entry) return
  const plans = project.setup?.runs.filter(plan => plan.body.serviceId === entry.serviceId && plan.body.serviceVersion === entry.serviceVersion) ?? []
  return plans.find(plan => plan.body.runId === project.setup?.flood?.secondaryExamples?.complete) ?? plans[0]
})
async function load() {
  catalog.value = await api.json<Service[]>('/services', { signal })
  const preferred = project.setup?.runs[0]?.body
  const initial = catalog.value.find(item => item.serviceId === preferred?.serviceId
    && item.serviceVersion === preferred.serviceVersion) ?? catalog.value[0]
  if (initial) choose(initial)
}
async function run() {
  const target = trial.value
  if (!target) return
  values.value = []; details.value = undefined
  if (target.body.parentRunId) {
    const predecessor = project.setup?.runs.find(item => item.body.runId === target.body.parentRunId)
    if (!predecessor) throw new Error(t('缺少父运行配置', 'Parent run configuration is missing'))
    const parent = await finish(await start(predecessor), () => undefined)
    if (parent.compute !== 'succeeded') { state.value = parent; return }
  }
  state.value = await finish(await start(target), result => { state.value = result })
  if (state.value.compute !== 'succeeded') return
  state.value = await collect(state.value, target.result)
  if (state.value.ingest !== 'ready') return
  const result = await manifest(target.result)
  details.value = result
  const binding = project.setup?.profile.resultBinding
  if (target.result === binding?.resultId && result.files[0]) {
    values.value = await Promise.all(binding.objects.map(({ id: objectId }) => sample(result.resultId,
      { objectId, gridVersion: result.gridVersion, simulationTime: result.files[0].simulationTime })))
  }
}
onMounted(() => { void perform(load) })
</script>

<template>
  <section class="suite-page" data-testid="page-P11">
    <ProductionComputePanel mode="catalog" />
    <RoleActionGuard
      :required-roles="['operator']"
      action-label-zh="在线试调算法服务并接收成果"
      action-label-en="running algorithm test invocations"
    />
    <header><p>{{ t('查看已登记版本、输入条件，并通过平台试调受控算例。', 'Review registered versions and required inputs, then run a controlled case through the platform.') }}</p></header>
    <p v-if="error" class="suite-banner suite-error" role="alert">{{ error }}</p>
    <div class="algorithm-layout">
      <section class="is3-panel suite-stack"><h2>{{ t('已登记服务', 'Registered services') }}</h2>
        <div class="catalog-toolbar">
          <ElInput v-model="query" clearable data-testid="algorithm-search"
            :aria-label="t('搜索算子', 'Search services')"
            :placeholder="t('搜索名称、编号、版本或输入', 'Search name, ID, version or inputs')" />
          <ElSelect v-model="filter" :aria-label="t('算法领域', 'Algorithm domains')" class="catalog-domain">
            <ElOption value="" :label="t('全部服务', 'All services')" />
            <ElOption v-for="id in kinds" :key="id" :value="id" :label="filterLabel(id)" />
          </ElSelect>
        </div>
        <ViewportTable :data="items" size="small" fill :row-class-name="serviceRowClass"
         :aria-label="t('算法服务表', 'Algorithm services table')" @sort-change="sortBy"
          :empty-text="busy ? t('正在读取服务…', 'Loading services…') : query.trim() || filter
            ? t('没有匹配的算子。', 'No matching services.') : t('当前项目还没有已登记服务。', 'No services are registered for this project.')">
          <ElTableColumn prop="serviceId" :label="t('算子编号', 'Service ID')" min-width="164" sortable="custom">
            <template #default="{ row }">
              <ElButton link type="primary" class="service-pick" :data-testid="'algorithm-' + row.serviceId"
                :aria-pressed="matchesSelection(row)" :disabled="busy" @click="choose(row)"><code>{{ row.serviceId }}</code></ElButton>
            </template>
          </ElTableColumn>
          <ElTableColumn prop="name" :label="t('服务名称', 'Service name')" min-width="130" sortable="custom">
            <template #default="{ row }">{{ label(row) }}</template>
          </ElTableColumn>
          <ElTableColumn prop="serviceVersion" :label="t('版本', 'Version')" min-width="82" sortable="custom" />
          <ElTableColumn :label="t('所需输入', 'Required inputs')" min-width="140" show-overflow-tooltip>
            <template #default="{ row }">{{ row.requiredInputs.join(' / ') || t('受控样例', 'Controlled fixture') }}</template>
          </ElTableColumn>
          <ElTableColumn :label="t('运行就绪态', 'Readiness')" min-width="120">
            <template #default="{ row }">
              <ElTag size="small" :type="readinessTagType(readinessStatus(row))" :data-testid="'algorithm-readiness-' + row.serviceId">
                {{ readinessLabel(readinessStatus(row)) }}
              </ElTag>
            </template>
          </ElTableColumn>
          <ElTableColumn :label="t('接入方式', 'Provider mode')" min-width="135">
            <template #default="{ row }"><ElTag>{{ modeLabel(row.mode) }}</ElTag></template>
          </ElTableColumn>
        </ViewportTable>
        <ElPagination v-model:current-page="page" v-model:page-size="pageSize" :page-sizes="[10, 20, 50]"
          :total="total" :pager-count="5" layout="total, sizes, prev, pager, next" small
          :aria-label="t('算子目录分页', 'Service catalog pagination')" data-testid="algorithm-pagination" class="catalog-pagination" />
      </section>
      <aside class="is3-panel suite-stack"><h2>{{ t('算子契约与平台试调', 'Service contract and platform trial') }}</h2>
        <div v-if="selected" class="suite-banner">
          <p><strong>{{ label(selected) }}</strong> · <code>{{ selected.serviceId }} · {{ selected.serviceVersion }}</code></p>
          <p>{{ t('所需输入', 'Required inputs') }} · {{ selected.requiredInputs.join(' / ') || t('受控样例', 'Controlled fixture') }}</p>
        </div>
        <PipelineFlowStrip
          v-if="selected"
          :algo-status="readinessStatus(selected)"
          :storage-status="state?.ingest === 'ready' ? 'ready' : 'pending'"
          :twin-status="details ? 'ready' : 'pending'"
          :input-param="selected.pluginContract?.inputParam || 'pluginDataConfig'"
          :output-param="selected.pluginContract?.outputParam || 'records'"
          :target-table="selected.outputTargetTable || 'analysis_result'"
        />
        <ElAlert
          v-if="selected && readinessStatus(selected) !== 'ready'"
          type="warning"
          :closable="false"
          data-testid="algorithm-not-ready-alert"
          :title="readinessStatus(selected) === 'catalog_only'
            ? t('当前仅完成服务目录登记，尚未挂载可执行容器镜像，已拦截试调。', 'Catalog-only entry without runtime image; invocation blocked.')
            : t('专业计算实服当前离线，请恢复后重试。', 'Professional runtime service is offline.')"
        />
        <ElButton type="primary" class="is3-control primary" data-testid="algorithm-run" native-type="button"
          :disabled="busy || !trial || readinessStatus(selected) !== 'ready'" @click="perform(run)">{{ t('试调所选算子', 'Run selected algorithm') }}</ElButton>
        <p v-if="state" data-testid="algorithm-state"><code>{{ state.runId }}</code> · {{ state.compute }} / {{ state.ingest }}</p>
        <details><summary>{{ t('查看注册字段（只读）', 'Registration fields (read only)') }}</summary>
          <dl class="suite-card-detail"><dt>{{ t('服务标识', 'Service identifier') }}</dt><dd><code>service_id</code></dd>
            <dt>{{ t('字段对应', 'Field mapping') }}</dt><dd><code>objectId → object_id</code></dd></dl>
          <p>{{ t('新增注册由已获准的服务端适配完成。', 'New registrations are handled by the authorized server adapter.') }}</p>
        </details>
      </aside>
    </div>
    <section v-if="details" class="is3-panel suite-stack" data-testid="algorithm-manifest"><h2>{{ t('成果清单', 'Result manifest') }} · {{ details.resultId }}</h2>
      <ManifestFilesTable :files="details.files" />
      <div v-if="values.length" class="suite-actions"><ElTag v-for="value in values" :key="value.objectId" class="suite-tag">{{ value.objectId }} · {{ value.displayValue?.toFixed(1) ?? '—' }} {{ value.displayUnit }}</ElTag></div>
    </section>
  </section>
</template>

<style scoped>
.algorithm-layout { display: grid; grid-template-columns: minmax(0, 1.85fr) minmax(255px, 1fr); gap: 10px; align-items: start; }
.catalog-toolbar { display: flex; flex-wrap: wrap; gap: 8px; }
.catalog-toolbar > .el-input { flex: 1 1 210px; max-width: 420px; min-width: 0; }
.catalog-domain { width: min(100%, 160px); }
.catalog-pagination { justify-content: flex-end; flex-wrap: wrap; row-gap: 4px; }
.service-pick { font-weight: 600; }
:deep(.el-table__body tr.selected-service > td.el-table__cell) { background: var(--accent-soft); }
@media (max-width: 1120px) { .algorithm-layout { grid-template-columns: minmax(0, 1fr); } }
</style>
