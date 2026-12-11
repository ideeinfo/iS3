<script setup lang="ts">
import { computed } from 'vue'
import type { EChartsCoreOption } from 'echarts'
import WorkChart from '../../components/WorkChart.vue'
import { useWorkbench } from '../../workbench/context'
import { recordValue } from './analysisSchema'

const props = defineProps<{ value: Record<string, unknown> }>()
const { t } = useWorkbench()
const unit = computed(() => typeof props.value.unit === 'string' ? props.value.unit : '')
const metrics = computed(() => Object.entries(recordValue(props.value.metrics))
  .filter(([, value]) => typeof value === 'number' || typeof value === 'string'))
const names: Record<string, [string, string]> = {
  sampleCount: ['样本数', 'Samples'], anomalies: ['异常数', 'Anomalies'], sampleIntervalSeconds: ['采样间隔（秒）', 'Sample interval (s)'],
  trendPerInterval: ['每步变化', 'Change per interval'], rmse: ['均方根误差', 'RMSE'], min: ['最小值', 'Minimum'], max: ['最大值', 'Maximum'],
  cells: ['网格点数', 'Grid points'], step: ['计算步', 'Step'], waterLevelM: ['水位（m）', 'Water level (m)'],
  areaM2: ['淹没面积（m²）', 'Flooded area (m²)'], volumeM3: ['淹没体积（m³）', 'Flooded volume (m³)'],
  maxDepthM: ['最大水深（m）', 'Maximum depth (m)'], fillM3: ['填方（m³）', 'Fill (m³)'],
  cutM3: ['挖方（m³）', 'Cut (m³)'], points: ['测点数', 'Points'], maxAbsoluteChange: ['最大绝对变化', 'Maximum absolute change'],
}

function records(value: unknown) {
  return Array.isArray(value) ? value.map(recordValue) : []
}
function number(value: unknown) {
  return typeof value === 'number' && Number.isFinite(value) ? value : null
}
const chart = computed<EChartsCoreOption | null>(() => {
  const result = props.value
  const common = { tooltip: { trigger: 'axis' }, grid: { left: 52, right: 26, top: 45, bottom: 45 }, legend: {} }
  if (result.kind === 'profile') {
    const rows = records(result.sections)
    return { ...common, xAxis: { type: 'value', name: 'm', scale: true }, yAxis: { type: 'value', name: unit.value, scale: true },
      series: [{ name: t('相对基准变化', 'Change from baseline'), type: 'line',
        data: rows.map(row => ({ name: String(row.pointId), value: [number(row.station), number(row.change)] })) }] }
  }
  if (result.kind === 'forecast') {
    const observed = records(result.observations)
    const forecast = records(result.prediction)
    const valid = (row: Record<string, unknown>) => [String(row.sampledAt), number(row.value)]
    return { ...common, xAxis: { type: 'time' }, yAxis: { type: 'value', name: unit.value, scale: true },
      series: [
        { name: t('实测值', 'Observed'), type: 'line', data: observed.map(valid), showSymbol: false },
        { name: t('异常点', 'Anomaly'), type: 'scatter', data: observed.filter(row => row.excluded).map(valid) },
        { name: t('预测值', 'Forecast'), type: 'line', data: [...observed.slice(-1), ...forecast].map(valid), lineStyle: { type: 'dashed' } },
      ] }
  }
  if (Array.isArray(result.grid) && result.grid.length && Array.isArray(result.grid[0])) {
    const rows = result.grid as unknown[][]
    const values = rows.flatMap((row, y) => row.flatMap((value, x) => number(value) === null ? [] : [[x, y, Number(value)]]))
    if (!values.length) return null
    const range = values.map(row => row[2])
    const low = Math.min(...range)
    const high = Math.max(...range)
    const axes = (axis: unknown, length: number) => Array.isArray(axis)
      ? axis.map(value => typeof value === 'number' ? Number(value.toPrecision(8)).toString() : String(value))
      : Array.from({ length }, (_, index) => String(index))
    return { tooltip: { position: 'top' }, grid: { top: 20, bottom: 70, left: 60, right: 20 },
      xAxis: { type: 'category', data: axes(result.x, rows[0].length) },
      yAxis: { type: 'category', inverse: result.kind === 'inundation', data: axes(result.y, rows.length) },
      visualMap: { min: low, max: low === high ? low + 1 : high, orient: 'horizontal', left: 'center', bottom: 0,
        inRange: { color: ['#edf4fc', '#72aade', '#135e9b'] } },
      series: [{ name: unit.value, type: 'heatmap', data: values }] }
  }
  return null
})
</script>

<template>
  <WorkChart v-if="chart" :option="chart" :label="t('计算成果图', 'Analysis result chart')" :height="285" />
  <dl v-if="metrics.length" class="metric-list">
    <div v-for="[key, value] in metrics" :key="key">
      <dt>{{ names[key] ? t(...names[key]) : key }}</dt><dd>{{ value }}</dd>
    </div>
  </dl>
  <p v-if="!chart && !metrics.length">{{ t('可下载完整成果文件。', 'Download the full result file.') }}</p>
</template>

<style scoped>
.metric-list { display: grid; grid-template-columns: repeat(auto-fit, minmax(8rem, 1fr)); gap: 0.65rem; }
.metric-list div { border: 1px solid var(--line); border-radius: 6px; padding: 0.55rem; }
.metric-list dt { color: var(--muted); font-size: 0.82rem; }
.metric-list dd { margin: 0.3rem 0 0; font-variant-numeric: tabular-nums; }
</style>
