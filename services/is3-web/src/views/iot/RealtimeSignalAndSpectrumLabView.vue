<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { isMonitorPoint } from '../data/registrySource'
import { computed, ref, watch } from 'vue'
import type { EChartsOption } from 'echarts'
import { PlatformError } from '../../api/platformClient'
import WorkChart from '../../components/WorkChart.vue'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { projectClock } from '../../workbench/projectTime'
import { useClientList } from '../../workbench/useClientList'
import type { ListedObject } from '../projects/projectCatalog'
import { latestSample, rollingWindow } from './monitoringWindow'
import { spectrum } from './signalSpectrum'
import MonitoringRulesPanel from './MonitoringRulesPanel.vue'
import MonitoringSeriesPanel from './MonitoringSeriesPanel.vue'

type Observation = components['schemas']['Observation']
type IotWorkspace = components['schemas']['IotTwinWorkspace']
type Series = { point: string; series: Observation[] }
type Perspective = 'point' | 'device'
const { api, auth, bearer, project, locale, theme, t } = useWorkbench()
const iot = computed(() => project.setup?.iot)
const signalConfig = computed(() => iot.value?.signal)
const selectedTool = ref<'spectrum' | 'series' | 'rules'>(signalConfig.value ? 'spectrum' : 'series')
const defaultWindow = computed(() => {
  if (signalConfig.value) return [signalConfig.value.from, signalConfig.value.to]
  return ['', '']
})
const from = ref(defaultWindow.value[0])
const to = ref(defaultWindow.value[1])
const multi = computed(() => signalConfig.value?.mode === 'all' && (iot.value?.channels?.length ?? 0) <= 1)
const precision = computed(() => Math.min(12, Math.max(0, signalConfig.value?.decimals ?? project.setup?.profile.resultBinding?.decimals ?? 2)))
function thresholdFor(point: string) {
  const setup = iot.value
  const channel = setup?.points[point]?.channel ?? setup?.channel
  const rules = setup?.channels?.find(item => item.channel === channel)?.rules ?? setup?.rules
  return rules?.find(rule => rule.alarmLevel === 'High')
}
function exceeds(value: number, rule: ReturnType<typeof thresholdFor>) {
  if (!rule) return false
  switch (rule.operator) {
    case '>': return value > rule.threshold
    case '>=': return value >= rule.threshold
    case '<': return value < rule.threshold
    case '<=': return value <= rule.threshold
  }
}
const interval = ref(5)
const points = ref<ListedObject[]>([])
const bindings = ref<IotWorkspace['bindings']>([])
const pointsLoading = ref(false)
const perspective = ref<Perspective>('point')
const point = ref('')
const device = ref('')
const mode = ref<'live' | 'history'>('history')
const sourceFilter = ref<'all' | 'measured' | 'simulated'>('all')
const spanMinutes = ref(60)
const appliedRange = ref<readonly string[]>([])
const latest = computed(() => latestSample(source.value))
const sampleAge = computed(() => latest.value && last.value ? Math.round((last.value.getTime() - Date.parse(latest.value.sampledAt)) / 1000) : undefined)
const receiptDelay = computed(() => latest.value ? Math.round((Date.parse(latest.value.receivedAt) - Date.parse(latest.value.sampledAt)) / 1000) : undefined)
const busy = ref(false)
const issue = ref('')
const last = ref<Date>()
const source = ref<Series[]>([])
const minutes = ref(5)
watch([defaultWindow, signalConfig], ([range, config]) => {
  from.value = range[0]; to.value = range[1]; minutes.value = config?.intervalMinutes ?? 5
  const size = Math.ceil((Date.parse(range[1]) - Date.parse(range[0])) / 60_000)
  spanMinutes.value = Number.isFinite(size) && size > 0 ? Math.min(1440, size) : 60
}, { immediate:true })
const canRead = computed(() => auth.session?.allowedRoles.includes('viewer') || auth.session?.role === 'viewer')
const supportedPoints = computed(() => points.value.filter(isMonitorPoint))
const devices = computed(() => {
  const visiblePoints = new Set(points.value.map(item => String(item.objectId)))
  const configured = project.setup?.iot
  const active = bindings.value.filter(item => item.siteMode === project.site)
    .map(item => ({ pointId: item.pointId, deviceId: item.deviceId, channel: item.channelCode }))
  if (configured) {
    for (const [pointId, source] of Object.entries(configured.points)) {
      if (!active.some(row => row.pointId === pointId)) active.push({ pointId, deviceId: source.deviceId, channel: source.channel ?? configured.channel })
    }
  }
  return active.filter(binding => visiblePoints.has(String(binding.pointId))).map(binding => ({
    pointId: String(binding.pointId),
    label: `${binding.deviceId} / ${binding.channel}`,
  }))
})
const projectPoints = computed(() => supportedPoints.value.map(item => String(item.objectId)))
const deviceNames = computed(() => new Map(devices.value.map(binding => [binding.pointId, binding.label])))
const queryPoints = computed(() => {
  if (pointsLoading.value || project.setupLoading) return []
  if (perspective.value === 'point') return multi.value ? projectPoints.value : point.value ? [point.value] : []
  const selected = devices.value.find(binding => binding.label === device.value)
  return selected ? [selected.pointId] : []
})
let request: AbortController | undefined

watch(bearer, async (session, _, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => { controller.abort(); request?.abort() })
  points.value = []; source.value = []; last.value = undefined; issue.value = ''; busy.value = false; pointsLoading.value = false
  mode.value = 'history'
  appliedRange.value = []
  point.value = ''
  bindings.value = []
  if (!session) return
  pointsLoading.value = true
  try {
    points.value = await api.json<ListedObject[]>('/objects', { signal: controller.signal })
    if (!controller.signal.aborted) {
      const workspace = await api.json<IotWorkspace>('/iot/twin-bindings', { signal: controller.signal }).catch(() => undefined)
      if (!controller.signal.aborted) bindings.value = workspace?.bindings ?? []
    }
  } catch (error) {
    if (!controller.signal.aborted) showError(error)
  } finally {
    if (!controller.signal.aborted) pointsLoading.value = false
  }
}, { immediate: true })
watch(supportedPoints, options => {
  if (!options.some(item => String(item.objectId) === point.value)) {
    point.value = String(options[0]?.objectId ?? '')
  }
})
watch(devices, options => {
  if (!options.some(binding => binding.label === device.value)) device.value = options[0]?.label ?? ''
}, { immediate: true })
watch([() => JSON.stringify(queryPoints.value), mode, spanMinutes, minutes], (_, __, onCleanup) => {
  request?.abort()
  source.value = []
  appliedRange.value = []
  last.value = undefined
  busy.value = false
  issue.value = ''
  if (mode.value !== 'live' || !queryPoints.value.length) return
  void refresh()
  const timer = window.setInterval(() => { if (!busy.value) void refresh() }, 15000)
  onCleanup(() => { window.clearInterval(timer); request?.abort() })
})

function showError(error: unknown) {
  issue.value = error instanceof PlatformError ? `${error.code} · ${error.status}`
    : t('时序未能读取。', 'Observations could not be read.')
}
async function refresh() {
  const ids = queryPoints.value
  if (!canRead.value || !ids.length) return
  if (mode.value === 'live' && (!Number.isInteger(spanMinutes.value) || spanMinutes.value < 1 || spanMinutes.value > 1440)) {
    issue.value = t('实时窗口须为 1 至 1440 分钟。', 'Choose a live window between 1 and 1440 minutes.')
    return
  }
  const range = mode.value === 'live' ? rollingWindow(Date.now(), spanMinutes.value) : [from.value, to.value]
  const [start, end] = range
  const a = Date.parse(start)
  const b = Date.parse(end)
  const step = Number(minutes.value)
  issue.value = ''
  if (!/([+-]\d{2}:\d{2}|Z)$/i.test(start) || !/([+-]\d{2}:\d{2}|Z)$/i.test(end)
    || !Number.isFinite(a) || !Number.isFinite(b) || a > b || !Number.isInteger(step) || step < 1 || step > 1440
    || (b - a) / (step * 60000) > 5000) {
    issue.value = t('请输入带时区的起止时间，起点须早于终点，且时间格点至多 5000 个。', 'Enter zoned times in order, with no more than 5,000 sampling positions.')
    return
  }
  request?.abort()
  const controller = new AbortController()
  request = controller
  busy.value = true
  try {
    const results = await Promise.all(ids.map(async pointId => ({
      point: pointId, series: await api.json<Observation[]>('/observations', {
        query: { pointId, from: start, to: end }, signal: controller.signal,
      }),
    })))
    if (controller.signal.aborted) return
    const slots = new Set<number>()
    if (!signalConfig.value?.useObservationTimes) for (let current = a; current <= b; current += step * 60_000) slots.add(current)
    for (const item of results) {
      for (const entry of item.series) {
        const time = Date.parse(entry.sampledAt)
        if (Number.isFinite(time)) slots.add(time)
      }
    }
    timeline.value = [...slots].sort((first, second) => first - second)
    interval.value = step
    appliedRange.value = range
    source.value = results
    last.value = new Date()
  } catch (error) {
    if (!controller.signal.aborted) showError(error)
  } finally { if (!controller.signal.aborted) busy.value = false }
}

const timeline = ref<number[]>([])
const values = computed(() => source.value.map(({ point: id, series }) => {
  const samples = new Map(series.map(entry => [Date.parse(entry.sampledAt), entry]))
  return { point: id, unit: series.find(entry => entry.unit)?.unit ?? '',
    entries: timeline.value.map(time => {
      const sample = samples.get(time)
      return { time, value: sample?.value ?? null, recorded: sample !== undefined }
    }) }
}))
const viewRows = computed(() => values.value.flatMap(item => item.entries.map(entry => ({
  ...entry, point: item.point, device: deviceNames.value.get(String(item.point)), unit: item.unit,
}))))
const validFrames = computed(() => viewRows.value.filter(row => row.value !== null).length)
const peak = computed(() => viewRows.value.reduce<typeof viewRows.value[number] | undefined>((max, row) =>
  row.value != null && (max?.value == null || row.value > max.value) ? row : max, undefined))
const channelStatus = computed(() => values.value.map(item => {
  const observed = item.entries.flatMap(entry => entry.value === null ? [] : [entry.value])
  const first = observed[0]
  const latest = observed.at(-1)
  const windowPeak = observed.reduce<number | undefined>((highest, value) =>
    highest === undefined || value > highest ? value : highest, undefined)
  return { point: item.point, unit: item.unit, first, latest, windowPeak,
    latestAlarm: latest !== undefined && exceeds(latest,thresholdFor(item.point)),
    windowAlarm: observed.some(value => exceeds(value,thresholdFor(item.point))) }
}))
const power = computed(() => spectrum(values.value[0]?.entries ?? [], interval.value * 60000))
const ink = computed(() => theme.value === 'dark' ? '#acbdcd' : '#4d6275')
const lines = computed(() => theme.value === 'dark' ? '#3a4c60' : '#c8d3de')
const activeRule = computed(() => thresholdFor(queryPoints.value[0] ?? ''))
const activeUnit = computed(() => values.value[0]?.unit ?? (multi.value ? project.setup?.profile.resultBinding?.unit : '') ?? '')
const timeZoneLabel = computed(() => signalConfig.value?.timeZone || /([+-]\d{2}:\d{2}|Z)$/i.exec(from.value)?.[1])
const clock = computed(() => projectClock(locale.value, signalConfig.value?.timeZone, appliedRange.value.length ? [...appliedRange.value] : [from.value, to.value]))
const stamp = (time: number) => clock.value(time, from.value)
const sampleStatus = (row: { value: number | null; recorded: boolean }) => row.value !== null ? t('已采集', 'Observed')
  : row.recorded ? t('缺测 · 已记录', 'Missing · recorded') : t('缺测 · 未收到', 'Missing · not received')
const { query: rowSearch, items: visibleRows, total: rowTotal, page: rowPage, pageSize: rowsPerPage, sortBy: sortRows } = useClientList(viewRows, {
  text: row => [row.point, row.device, stamp(row.time), row.value, sampleStatus(row)],
  sortFields: {
    point: row => row.point,
    device: row => row.device,
    time: row => row.time,
    value: row => row.value,
  },
})
const rowKey = (row: typeof viewRows.value[number]) => `${String(row.point)}:${row.time}`
function sampleOrigin(sample: Observation): 'measured' | 'simulated' {
  const q = String(sample.quality ?? '').toLowerCase()
  return q === 'simulated' || q === 'extrapolated' || q === 'forecast' ? 'simulated' : 'measured'
}
const splitSeries = computed(() => {
  const out: Array<{
    key: string
    point: string
    origin: 'measured' | 'simulated'
    unit: string
    entries: Array<{ time: number; value: number | null; recorded: boolean }>
  }> = []
  for (const { point: id, series } of source.value) {
    const groups = new Map<string, { origin: 'measured' | 'simulated'; unit: string; map: Map<number, Observation> }>()
    for (const entry of series) {
      const origin = sampleOrigin(entry)
      if (sourceFilter.value !== 'all' && origin !== sourceFilter.value) continue
      const unit = entry.unit || ''
      const gKey = `${origin}::${unit}`
      let g = groups.get(gKey)
      if (!g) {
        g = { origin, unit, map: new Map() }
        groups.set(gKey, g)
      }
      g.map.set(Date.parse(entry.sampledAt), entry)
    }
    if (!groups.size && sourceFilter.value === 'all') {
      const fallbackUnit = series.find(e => e.unit)?.unit ?? ''
      groups.set(`measured::${fallbackUnit}`, { origin: 'measured', unit: fallbackUnit, map: new Map() })
    }
    for (const [gKey, g] of groups.entries()) {
      out.push({
        key: `${id}::${gKey}`,
        point: id,
        origin: g.origin,
        unit: g.unit,
        entries: timeline.value.map(time => {
          const sample = g.map.get(time)
          return { time, value: sample?.value ?? null, recorded: sample !== undefined }
        }),
      })
    }
  }
  return out
})
const unitAxes = computed(() => {
  const units = [...new Set(splitSeries.value.map(s => s.unit || '—'))]
  return units.length ? units : ['']
})
const lineChart = computed<EChartsOption>(() => {
  const axes = unitAxes.value
  const rightPadding = axes.length > 1 ? 56 + Math.max(0, axes.length - 2) * 52 : 22
  return {
    animation: false,
    grid: { left: 64, right: rightPadding, bottom: 28, top: 44 },
    tooltip: { trigger: 'axis' },
    legend: { textStyle: { color: ink.value } },
    xAxis: {
      type: 'time',
      axisLabel: { color: ink.value, formatter: value => stamp(Number(value)) },
      axisLine: { lineStyle: { color: lines.value } },
    },
    yAxis: axes.map((unit, idx) => ({
      type: 'value',
      name: unit,
      position: idx === 0 ? 'left' : 'right',
      offset: idx > 1 ? (idx - 1) * 52 : 0,
      nameTextStyle: { color: ink.value },
      axisLabel: { color: ink.value },
      splitLine: { show: idx === 0, lineStyle: { color: lines.value } },
    })),
    series: splitSeries.value.map(item => {
      const yAxisIndex = Math.max(0, axes.indexOf(item.unit || '—'))
      const originLabel = item.origin === 'simulated' ? t('模拟', 'Simulated') : t('实测', 'Measured')
      const seriesName = `${item.point} · ${originLabel}${item.unit ? ` (${item.unit})` : ''}`
      return {
        type: 'line',
        name: seriesName,
        yAxisIndex,
        connectNulls: false,
        showSymbol: true,
        lineStyle: item.origin === 'simulated' ? { type: 'dashed' } : undefined,
        data: item.entries.map(entry => [entry.time, entry.value]),
        markLine: thresholdFor(item.point) && item.origin === 'measured'
          ? { silent: true, data: [{ yAxis: thresholdFor(item.point)!.threshold }], lineStyle: { color: '#d93026' } }
          : undefined,
      }
    }),
  }
})
const frequencyChart = computed<EChartsOption>(() => ({
  animation: false, grid: { left: 68, right: 22, bottom: 36, top: 22 },
  tooltip: { trigger: 'axis' },
  xAxis: { type: 'value', name: 'Hz', axisLabel: { color: ink.value }, nameTextStyle: { color: ink.value } },
  yAxis: { type: 'value', axisLabel: { color: ink.value }, splitLine: { lineStyle: { color: lines.value } } },
  series: [{ type: 'line', data: power.value.map(item => [item.hz, item.amplitude]) }],
}))
</script>

<template>
  <article class="case-page" data-testid="p10-page">
    <ElRadioGroup v-model="selectedTool" class="monitoring-tools" :aria-label="t('监测工具', 'Monitoring tools')">
      <ElRadioButton value="series">{{ t('时序数据', 'Time series') }}</ElRadioButton>
      <ElRadioButton value="rules">{{ t('告警规则', 'Alert rules') }}</ElRadioButton>
      <ElRadioButton value="spectrum" :disabled="!canRead">{{ t('频谱诊断', 'Spectrum diagnostics') }}</ElRadioButton>
    </ElRadioGroup>
    <MonitoringSeriesPanel v-if="selectedTool === 'series'" :points="supportedPoints"
      :time-zone="project.setup?.flood?.replay?.timeZone || signalConfig?.timeZone || project.setup?.profile.resultBinding?.timeZone || 'Asia/Shanghai'"
      :initial-point="point" :initial-from="from" :initial-to="to" @changed="refresh" />
    <MonitoringRulesPanel v-else-if="selectedTool === 'rules'" :points="supportedPoints" />
    <ElEmpty v-else-if="!canRead" :description="t('当前账号没有查看监测时序的权限。', 'This account cannot read monitoring time series.')" />
    <div v-else class="case-split signal-grid">
      <ElCard shadow="never">
        <template #header><h2 class="card-title">{{ t('监测测点与时间窗', 'Monitoring points and time window') }}</h2></template>
        <ElForm label-position="top" @submit.prevent="refresh">
          <ElFormItem>
            <ElRadioGroup v-model="perspective" size="small" :aria-label="t('通道视角', 'Channel perspective')">
              <ElRadioButton value="point">{{ t('按测点', 'By point') }}</ElRadioButton>
              <ElRadioButton value="device">{{ t('按设备', 'By device') }}</ElRadioButton>
            </ElRadioGroup>
          </ElFormItem>
          <ElFormItem v-if="perspective === 'device'" :label="t('设备通道', 'Device channel')">
            <ElSelect v-if="devices.length || pointsLoading" v-model="device" filterable :loading="pointsLoading"
              :aria-label="t('设备通道', 'Device channel')" data-testid="p10-device">
              <ElOption v-for="binding in devices" :key="binding.label" :value="binding.label" :label="`${binding.label} · ${binding.pointId}`" />
            </ElSelect>
            <p v-else class="case-caption" role="status">{{ t('当前项目没有可读取的设备通道映射。', 'No readable device channel mappings are available for this project.') }}</p>
          </ElFormItem>
          <ElFormItem v-else-if="!multi" :label="t('测点', 'Point')">
            <ElSelect v-model="point" data-testid="p10-point-picker" :aria-label="t('测点', 'Point')">
              <ElOption v-for="item in supportedPoints" :key="String(item.objectId)" :value="String(item.objectId)"
                :label="`${item.objectId} · ${item.name}`" />
            </ElSelect>
          </ElFormItem>
          <div v-else class="case-stack">
            <div v-for="id in projectPoints" :key="id" class="case-row"><strong>{{ id }}</strong>
              <ElTag v-if="channelStatus.find(item => String(item.point) === String(id))?.windowAlarm"
                size="small" type="danger">{{ t('窗口超限', 'Above threshold in window') }}</ElTag>
            </div>
          </div>
          <ElFormItem :label="t('数据来源', 'Data source')">
            <ElRadioGroup v-model="sourceFilter" size="small" data-testid="p10-source-filter">
              <ElRadioButton value="all">{{ t('全部', 'All') }}</ElRadioButton>
              <ElRadioButton value="measured">{{ t('实测', 'Measured') }}</ElRadioButton>
              <ElRadioButton value="simulated">{{ t('模拟', 'Simulated') }}</ElRadioButton>
            </ElRadioGroup>
          </ElFormItem>
          <ElFormItem :label="t('时间模式', 'Time mode')">
            <ElRadioGroup v-model="mode" size="small" data-testid="p10-time-mode">
              <ElRadioButton value="history">{{ t('历史','History') }}</ElRadioButton>
              <ElRadioButton value="live">{{ t('实时','Live') }}</ElRadioButton>
            </ElRadioGroup>
          </ElFormItem>
          <ElFormItem v-if="mode === 'live'" :label="t('窗口（分钟）','Window (minutes)')">
            <ElInputNumber v-model="spanMinutes" :min="1" :max="1440" data-testid="p10-span" />
          </ElFormItem>
          <ElFormItem v-if="mode === 'history'" :label="t('起始时间', 'From')"><ElInput v-model.trim="from" data-testid="p10-from" required /></ElFormItem>
          <ElFormItem v-if="mode === 'history'" :label="t('结束时间', 'To')"><ElInput v-model.trim="to" data-testid="p10-to" required /></ElFormItem>
          <ElFormItem :label="t('采样间隔（分钟）', 'Sampling interval (minutes)')"><ElInputNumber v-model="minutes" :min="1" :max="1440" /></ElFormItem>
          <div class="case-stack">
            <ElButton type="primary" native-type="submit" :loading="busy" :disabled="!queryPoints.length"
              data-testid="p10-refresh">{{ t('读取时序数据', 'Load time series') }}</ElButton>

          </div>
          <div v-if="mode === 'live' && last" class="case-stack case-caption" role="status" data-testid="p10-freshness">
            <span>{{ t('实时窗口', 'Live window') }} · {{ stamp(Date.parse(appliedRange[0])) }} – {{ stamp(Date.parse(appliedRange[1])) }} · {{ timeZoneLabel }}</span>
            <template v-if="latest"><span>{{ t('最近采样','Latest sample') }} · <time :datetime="latest.sampledAt">{{ latest.sampledAt }}</time></span>
              <span>{{ t('距采样','Sample age') }} {{ sampleAge }} s · {{ t('接收延迟','Receipt delay') }} {{ receiptDelay }} s</span></template>
            <span v-else>{{ t('窗口内暂无样本','No samples in window') }}</span>
          </div>
          <p v-if="last" class="case-caption" role="status">{{ t('最近读取', 'Last refresh') }} · {{ last.toLocaleTimeString(locale) }}</p>
        </ElForm>
        <ElAlert v-if="issue" :title="issue" type="error" :closable="false" />
      </ElCard>
      <div class="case-stack">
        <ElCard shadow="never">
          <template #header>
            <div class="case-row">
              <h2 class="card-title">{{ t('采集时序', 'Observation series') }}<template v-if="timeZoneLabel"> · {{ timeZoneLabel }}</template></h2>
              <ElTag v-if="activeRule" type="warning" size="small">{{ t('通道告警阈值','Channel alert threshold') }} · {{ activeRule.operator }} {{ activeRule.threshold }} {{ activeUnit }}</ElTag>
            </div>
          </template>
          <WorkChart v-if="source.length" data-testid="p10-chart" :option="lineChart" :label="t('测点采集值曲线，缺测处断开', 'Observed values with breaks at missing points')" :height="250" />
          <ElEmpty v-else :image-size="44" :description="t('读取时序数据后可核对曲线。', 'Load time series to inspect the chart.')" />
          <div v-if="activeRule && source.length" class="case-row">
            <div v-for="item in channelStatus" :key="String(item.point)" class="case-stack" :data-testid="`p10-point-${item.point}`"
              :data-alarm="item.latestAlarm" :data-window-alarm="item.windowAlarm" :class="{ 'case-error': item.windowAlarm }">
              <strong>{{ item.point }} · {{ t('最新观测', 'Latest observation') }} · {{ item.latest?.toFixed(precision) ?? '—' }} {{ item.unit }}</strong>
              <small>{{ t('首条', 'First') }} · {{ item.first?.toFixed(precision) ?? '—' }} {{ item.unit }}</small>
              <small>{{ t('窗口峰值', 'Window peak') }} · {{ item.windowPeak?.toFixed(precision) ?? '—' }} {{ item.unit }}</small>
              <ElTag v-if="item.windowAlarm" size="small" type="danger">{{ t('窗口超限', 'Above threshold in window') }}</ElTag>
            </div>
          </div>
        </ElCard>
        <div class="case-split">
          <ElCard shadow="never">
            <template #header><h2 class="card-title">{{ t('快速傅里叶变换频谱', 'FFT spectrum') }}</h2></template>
            <WorkChart v-if="power.length" :option="frequencyChart" :label="t('去均值后的频谱', 'Mean-removed spectrum')" :height="190" />
            <p v-else class="case-caption">{{ t('频谱至少需要四条等间隔的实测记录。', 'A spectrum requires at least four equally spaced observed samples.') }}</p>
          </ElCard>
          <ElCard shadow="never">
            <template #header><h2 class="card-title">{{ t('窗口统计与超限摘要', 'Window and threshold summary') }}</h2></template>
            <ElDescriptions :column="1" size="small">
              <ElDescriptionsItem :label="t('峰值', 'Peak')">{{ peak ? `${peak.point} · ${peak.value?.toFixed(precision)} ${peak.unit}` : '—' }}</ElDescriptionsItem>
              <ElDescriptionsItem :label="t('有效帧 / 缺测帧', 'Observed / missing frames')">{{ validFrames }} / {{ viewRows.length - validFrames }}</ElDescriptionsItem>
            </ElDescriptions>
          </ElCard>
        </div>
        <ElCard v-if="source.length" shadow="never">
          <template #header><h2 class="card-title">{{ t('逐时数值', 'Values by time') }}</h2></template>
          <ElInput v-model="rowSearch" clearable class="is3-list-search signal-table-search" data-testid="p10-row-search"
            :aria-label="t('搜索逐时数值', 'Search time values')" :placeholder="t('搜索测点、设备或时间', 'Search point, device or time')" />
          <ViewportTable :data="visibleRows" :row-key="rowKey" @sort-change="sortRows"
            :empty-text="t('没有匹配的时序记录。', 'No matching time series records.')" data-testid="p10-values">
            <ElTableColumn prop="point" :label="t('测点', 'Point')" sortable="custom" min-width="90" />
            <ElTableColumn prop="device" :label="t('设备', 'Device')" sortable="custom" min-width="126">
              <template #default="{ row }">{{ row.device ?? '—' }}</template>
            </ElTableColumn>
            <ElTableColumn prop="time" :label="t('采集时间', 'Sample time')" sortable="custom" min-width="110">
              <template #default="{ row }">{{ stamp(row.time) }}</template>
            </ElTableColumn>
            <ElTableColumn prop="value" :label="t('数值', 'Value')" sortable="custom" min-width="108">
              <template #default="{ row }">
                <span :data-state="row.value === null ? 'missing' : 'observed'" :data-testid="`p10-${row.point}-${stamp(row.time)}`">
                  {{ row.value === null ? t('缺测', 'Missing') : `${row.value.toFixed(precision)} ${row.unit}` }}
                </span>
              </template>
            </ElTableColumn>
            <ElTableColumn :label="t('状态', 'Status')" min-width="146">
              <template #default="{ row }">{{ sampleStatus(row) }}</template>
            </ElTableColumn>
          </ViewportTable>
          <ElPagination v-model:current-page="rowPage" v-model:page-size="rowsPerPage" :total="rowTotal"
            :page-sizes="[10, 20, 50]" :pager-count="5" size="small" layout="total, sizes, ->, prev, pager, next"
            class="is3-list-pagination" data-testid="p10-row-pagination" />
        </ElCard>
      </div>
    </div>
  </article>
</template>

<style scoped>
.monitoring-tools { margin-bottom:.65rem; }
.card-title { margin: 0; font-size: 14px; font-weight: 600; }
.case-page .signal-grid { grid-template-columns: minmax(195px, .7fr) minmax(0, 2fr); }
.signal-table-search { margin-bottom: 8px; }
@media (max-width: 760px) { .case-page .signal-grid { grid-template-columns: 1fr; } }
</style>
