<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import ProjectAudit from './ProjectAudit.vue'
import { RouterLink, useRoute } from 'vue-router'
import { routes } from '../../router/routes'
import { resolveApparatus } from '../../workbench/apparatus'
import { useClientList } from '../../workbench/useClientList'
import { useWorkbench } from '../../workbench/context'
import { usePageActions, type Model } from '../duty/workbenchActions'

const { api, auth, project, bearer, demoClock, trace, t } = useWorkbench()
const { busy, fault, run, describe } = usePageActions()
const route = useRoute()
const apparatus = ['2-1', '2-2', '2-4', '2-5', '2-6'].map(resolveApparatus).filter(item => item !== undefined)
const selected = computed(() => resolveApparatus(route.query.apparatus))
const links = computed(() => selected.value?.paths.flatMap(path =>
  path === route.path ? [] : routes.filter(entry => entry.path === path && entry.component)) ?? [])
const clockInput = ref(demoClock.value)
const clockError = ref(false)
type Probe = 'assets' | 'offline' | 'manifest'
type CheckResult = { kind: 'assets' | 'manifest'; count: number } | { kind: 'offline'; batchId: string; count: number }
const probe = ref<Probe>('assets')
const role = computed(() => auth.session?.role)
const batchId = computed(() => project.setup?.workflows?.offline?.transfer.batchId)
const allowedRoles = {
  assets: ['project_admin'],
  offline: ['operator'],
  manifest: ['project_admin', 'iot_engineer', 'operator'],
}
const canCheck = computed(() => allowedRoles[probe.value].includes(role.value ?? ''))
const probeHint = computed(() => {
  if (!canCheck.value) {
    if (probe.value === 'assets') return t('工程资产核查需要工程与数据管理员岗位。', 'Checking project assets requires the Project and Data Administrator role.')
    if (probe.value === 'offline') return t('离线批次核查需要业务运行员岗位。', 'Checking an offline batch requires the Operations Operator role.')
    return t('当前岗位无法读取 MCP 能力清单。', 'Your role cannot read the MCP capability manifest.')
  }
  if (probe.value !== 'offline') return ''
  if (project.setupLoading) return t('正在读取工程配置…', 'Loading project configuration…')
  if (project.setupError) return t('工程配置读取失败。', 'Could not read project configuration.')
  return batchId.value ? '' : t('当前工程尚未配置离线批次。', 'This project has no offline batch configured.')
})
const result = ref<CheckResult>()
const resultText = computed(() => {
  const info = result.value
  if (!info) return ''
  if (info.kind === 'offline') return info.batchId + ' · ' + t(`已核对文件 ${info.count} 项`, `${info.count} verified files`)
  if (info.kind === 'manifest') return t(`注册服务 ${info.count} 项`, `${info.count} registered services`)
  return info.count ? t(`可读取资产版本 ${info.count} 项`, `${info.count} readable asset versions`)
    : t('暂无可读取的资产版本。', 'No readable asset versions.')
})
let requests = new AbortController()
const requestRows = computed(() => trace.value.map(entry => ({
  request: entry.method + ' ' + entry.path,
  idempotencyKey: entry.idempotencyKey ?? '—',
  runId: entry.runId ?? '—',
  status: entry.status,
  durationMs: entry.durationMs,
  scenarioTime: entry.demoClock ?? '—',
  timestamp: utc(entry.serverTime),
})))

const { query, page, pageSize, items, total, sortBy, reset } = useClientList(requestRows, {
  text: row => [row.request, row.runId, row.status, row.idempotencyKey, row.timestamp, row.scenarioTime],
  sortFields: {
    request: row => row.request,
    status: row => row.status,
    durationMs: row => row.durationMs,
    timestamp: row => row.timestamp === '—' ? null : row.timestamp,
  },
})

watch(demoClock, value => { clockInput.value = value })
watch(bearer, () => {
  probe.value = role.value === 'project_admin' ? 'assets' : role.value === 'operator' ? 'offline' : 'manifest'
  clockError.value = false
  reset()
}, { immediate: true })
watch([bearer, probe, batchId], () => {
  requests.abort()
  requests = new AbortController()
  result.value = undefined
  fault.value = null
}, { flush: 'sync' })
onBeforeUnmount(() => requests.abort())

function applyTime() {
  const value = clockInput.value.trim()
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:Z|[+-]\d{2}:\d{2})$/.test(value) || !Number.isFinite(Date.parse(value))) {
    clockError.value = true
    return
  }
  clockError.value = false
  demoClock.value = value
}

function inspect() {
  if (probeHint.value) return
  const signal = requests.signal
  const kind = probe.value
  const batch = batchId.value
  return run('probe', async () => {
    result.value = undefined
    try {
      switch (kind) {
        case 'assets': {
          const items = await api.json<Model<'FileMeta'>[]>('/open/assets', { signal })
          if (!signal.aborted) result.value = { kind, count: items.length }
          break
        }
        case 'manifest': {
          const manifest = await api.json<Model<'McpCapabilityManifest'>>('/mcp/manifest', { signal })
          if (!signal.aborted) result.value = { kind, count: manifest.servers.length }
          break
        }
        case 'offline': {
          if (!batch) return
          const status = await api.json<Model<'SyncState'>>('/offline/imports/{batchId}', { params: { batchId: batch }, signal })
          if (!signal.aborted) result.value = { kind, batchId: status.batchId, count: status.verifiedFiles }
          break
        }
      }
    } catch (failure) {
      if (!signal.aborted) throw failure
    }
  })
}

function utc(header: string | null) {
  const instant = header ? Date.parse(header) : Number.NaN
  return Number.isFinite(instant) ? new Date(instant).toISOString() : '—'
}
</script>

<template>
  <section class="view">
    <section class="panel"><div class="panel-title"><h2>{{ t('装置验收视图', 'Apparatus acceptance views') }}</h2>
      <RouterLink v-if="selected" class="control" to="/ops/audit-and-shells">{{ t('清除筛选', 'Clear filter') }}</RouterLink></div>
      <div class="apparatus-grid"><RouterLink v-for="item in apparatus" :key="item.id" class="list-entry apparatus-link"
        :class="{ active: selected?.id === item.id }" :data-testid="`p24-shell-${item.id}`" :to="{ path: '/ops/audit-and-shells', query: { apparatus: item.id } }">
        <code>{{ item.id }}</code><strong>{{ t(item.zh, item.en) }}</strong></RouterLink></div>
      <div v-if="selected" class="active-shell" data-testid="p24-active-shell"><strong>{{ selected.id }} · {{ t(selected.zh, selected.en) }}</strong>
        <nav class="actions" :aria-label="t('装置职责菜单', 'Apparatus navigation')" data-testid="p24-shell-nav">
          <RouterLink v-for="link in links" :key="link.path" class="control" :to="link.path">{{ t(link.zh, link.en) }}</RouterLink></nav></div>
    </section>

    <section class="panel" data-testid="p24-settings-migration-hint">
      <div class="panel-title">
        <h2>{{ t('外部数据源与 AI 模型配置已独立拆分', 'External Data Sources & AI Models') }}</h2>
        <div class="actions">
          <RouterLink class="control" to="/settings/data-sources" data-testid="p24-goto-data-sources">
            {{ t('前往外部数据源配置', 'Open Data Sources') }}
          </RouterLink>
          <RouterLink class="control" to="/settings/ai-models" data-testid="p24-goto-ai-models">
            {{ t('前往 AI 模型配置', 'Open AI Models') }}
          </RouterLink>
        </div>
      </div>
      <p class="hint">
        {{ t('Copernicus CDSE、国家天地图与 OpenAI / Gemini / DeepSeek / Qwen / Cloudflare 五大 AI 厂商已迁至「系统管理」独立菜单，本页专注于装置验收、项目审计与请求诊断。', 'External data sources and multi-provider AI settings now have dedicated menus under System Management.') }}
      </p>
    </section>
    <ProjectAudit />
  <div class="grid split">
      <section class="panel connectivity"><div class="panel-title"><h2>{{ t('基准时刻与连通核查', 'Reference time and connectivity') }}</h2></div>
        <ElForm @submit.prevent="applyTime" label-position="top"><ElFormItem :label="t('业务模拟时间（含 UTC 偏移）', 'Scenario time (with UTC offset)')"><ElInput v-model="clockInput" data-testid="p24-clock" /></ElFormItem>
          <div class="actions"><ElButton native-type="submit" class="control" data-testid="p24-apply-clock">{{ t('应用模拟时间', 'Apply simulation time') }}</ElButton><code data-testid="p24-applied-clock">{{ demoClock || '—' }}</code></div></ElForm>
        <p v-if="clockError" class="hint" role="alert">{{ t('请输入带时区的日期与时间，如 2026-11-16T08:35:00+08:00。', 'Enter a date and time with an offset, such as 2026-11-16T08:35:00+08:00.') }}</p>
        <div class="actions probe"><label class="field">{{ t('核查项', 'Check') }}<ElSelect v-model="probe" data-testid="p24-probe-type">
          <ElOption value="assets" :label="t('工程资产', 'Project assets')" />
          <ElOption value="offline" :label="t('离线批次', 'Offline batch')" />
          <ElOption value="manifest" :label="t('MCP 能力清单', 'MCP capability manifest')" />
        </ElSelect></label>
          <ElButton type="primary" class="control primary" :loading="busy === 'probe'" :disabled="!!probeHint" data-testid="p24-probe" @click="inspect">{{ t('发起连通核查', 'Run connectivity check') }}</ElButton></div>
        <p v-if="probe === 'offline' && batchId && canCheck" class="hint" data-testid="p24-probe-batch">{{ t('当前批次', 'Current batch') }} · <code>{{ batchId }}</code></p>
        <p v-if="probeHint" class="hint" role="status" data-testid="p24-probe-unavailable">{{ probeHint }}</p>
        <p v-if="resultText" class="hint" role="status" data-testid="p24-result">{{ resultText }}</p>
        <p v-if="fault" class="fault" role="alert" data-testid="p24-error">{{ describe(fault) }}</p></section>
    <ElCard shadow="never" class="trace">
      <template #header><div class="panel-title"><h2>{{ t('本会话请求追踪', 'Requests in this session') }}</h2></div></template>
      <ElInput v-model="query" clearable data-testid="p24-trace-search" class="trace-search"
        :aria-label="t('搜索本会话请求', 'Search session requests')"
        :placeholder="t('搜索路径、运行号、状态码或幂等键', 'Search path, run ID, status or idempotency key')" />
      <ViewportTable :data="items" size="small" fill :aria-label="t('本会话请求表', 'Session request table')"
       @sort-change="sortBy" :empty-text="query.trim()
          ? t('没有匹配的请求。', 'No matching requests.') : t('本会话还没有平台请求。', 'No platform requests in this session yet.')">
        <ElTableColumn prop="request" :label="t('请求', 'Request')" min-width="190" sortable="custom">
          <template #default="{ row }"><code data-testid="p24-trace-row">{{ row.request }}</code></template>
        </ElTableColumn>
        <ElTableColumn prop="idempotencyKey" :label="t('幂等键', 'Idempotency key')" min-width="120" />
        <ElTableColumn prop="runId" :label="t('运行编号', 'Run ID')" />
        <ElTableColumn prop="status" :label="t('状态码', 'Status')" width="83" sortable="custom">
          <template #default="{ row }"><ElTag :type="row.status < 400 ? 'success' : 'warning'">{{ row.status }}</ElTag></template>
        </ElTableColumn>
        <ElTableColumn prop="durationMs" :label="t('耗时', 'Duration')" width="83" sortable="custom">
          <template #default="{ row }"><span data-testid="p24-duration">{{ row.durationMs }} ms</span></template>
        </ElTableColumn>
        <ElTableColumn :label="t('仿真时刻', 'Scenario time')" min-width="145">
          <template #default="{ row }"><span data-testid="p24-request-clock">{{ row.scenarioTime }}</span></template>
        </ElTableColumn>
        <ElTableColumn prop="timestamp" :label="t('真实 UTC 时间', 'Actual UTC time')" min-width="160" sortable="custom">
          <template #default="{ row }"><span data-testid="p24-utc">{{ row.timestamp }}</span></template>
        </ElTableColumn>
      </ViewportTable>
      <ElPagination v-model:current-page="page" v-model:page-size="pageSize" :page-sizes="[10, 20, 50]"
        :total="total" :pager-count="5" layout="total, sizes, prev, pager, next" small
        :aria-label="t('请求追踪分页', 'Request trace pagination')" data-testid="p24-pagination" class="trace-pagination" />
    </ElCard>
    </div>
  </section>
</template>

<style scoped>
.apparatus-grid { display:grid; grid-template-columns:repeat(5,minmax(0,1fr)); gap:7px; }.apparatus-link { color:var(--text); text-decoration:none; }.apparatus-link code { color:var(--accent); }.apparatus-link.active { background:var(--accent-soft); border-color:var(--accent); }.active-shell { margin-top:10px; }.probe { align-items:end; }.trace { grid-row:1; grid-column:1; }.split > .panel { grid-column:2; }.trace .panel-title { margin:0; }
.trace-search { width:min(100%, 356px); margin-block-end:8px; }
.trace-pagination { justify-content:flex-end; flex-wrap:wrap; row-gap:4px; margin-block-start:8px; }
.connectivity { min-width:0; overflow-wrap:anywhere; }
.connectivity .probe .field { flex:1 1 10rem; min-width:0; }
.connectivity .probe { flex-wrap:wrap; }
@media (max-width:860px) { .view .grid.split { grid-template-columns:1fr; } .split > .panel,.trace { grid-column:1; grid-row:auto; } }
@media (max-width:980px) { .apparatus-grid { grid-template-columns:repeat(auto-fit,minmax(125px,1fr)); } }
</style>
