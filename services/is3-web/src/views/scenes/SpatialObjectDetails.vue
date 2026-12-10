<script setup lang="ts">
import { computed } from 'vue'
import { useWorkbench } from '../../workbench/context'
import type { SpatialTarget } from './spatialResultGeometry'
import type { SpatialResult, SpatialResultState, SpatialTargetState } from './useSpatialResults'

const props = defineProps<{
  targets: SpatialTarget[]
  selected?: SpatialTarget
  result?: SpatialResult
  state: SpatialResultState
  targetState: SpatialTargetState
  timeZone: string
}>()
const emit = defineEmits<{ select: [key: string]; retryTargets: []; retryResult: [] }>()
const { t, locale } = useWorkbench()
const number = computed(() => new Intl.NumberFormat(locale.value, { minimumFractionDigits: 2, maximumFractionDigits: 2 }))
const percent = computed(() => new Intl.NumberFormat(locale.value, { style: 'percent', minimumFractionDigits: 2, maximumFractionDigits: 2 }))
const date = computed(() => new Intl.DateTimeFormat(locale.value, {
  timeZone: props.timeZone, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit',
  hourCycle: 'h23', timeZoneName: 'short',
}))
function amount(value: number | null | undefined, unit: string) {
  return value != null && Number.isFinite(value) ? number.value.format(value) + ' ' + unit : '—'
}
</script>

<template>
  <section class="spatial-details" :aria-label="t('对象空间成果', 'Object spatial results')" data-testid="p17-spatial-panel">
    <label v-if="targets.length" class="spatial-target-field">
      <span>{{ t('计算对象', 'Analysis object') }}</span>
      <ElSelect :model-value="selected?.key || ''" :placeholder="t('选择计算对象', 'Select an analysis object')"
        clearable filterable :aria-label="t('计算对象', 'Analysis object')" data-testid="p17-spatial-selector"
        @update:model-value="emit('select', $event || '')">
        <ElOption v-for="target in targets" :key="target.key" :value="target.key" :label="target.name + ' · ' + target.id" />
      </ElSelect>
    </label>
    <p v-else-if="targetState !== 'empty'" :role="targetState === 'loading' ? 'status' : 'alert'">
      {{ targetState === 'loading' ? t('正在读取计算范围…', 'Loading analysis geometry…')
        : targetState === 'denied' ? t('当前会话无权读取计算范围。', 'This session cannot read the analysis geometry.')
        : t('计算边界或建筑轮廓暂不可读。', 'The analysis boundary or footprints are unavailable.') }}
      <ElButton v-if="targetState === 'failed'" size="small" @click="emit('retryTargets')">{{ t('重试', 'Retry') }}</ElButton>
    </p>
    <template v-if="selected">
      <div class="spatial-selection" data-testid="p17-spatial-selected">
        <strong>{{ selected.name }}</strong><code>{{ selected.id }}</code>
      </div>
      <template v-if="result">
        <dl :data-run-id="result.runId" :data-revision="result.configurationVersion" data-testid="p17-spatial-metrics">
          <dt>{{ t('计算范围面积', 'Analysis area') }}</dt><dd data-metric="area">{{ amount(result.areaM2, 'm²') }}</dd>
          <dt>{{ t('平均地面高程', 'Mean terrain elevation') }}</dt><dd data-metric="ground">{{ amount(result.ground.meanGroundM, 'm ' + result.verticalDatum) }}</dd>
          <dt>{{ t('地形覆盖率', 'Terrain coverage') }}</dt><dd data-metric="terrain-coverage">{{ percent.format(result.ground.coverage) }}</dd>
          <dt>{{ t('受淹面积', 'Inundated area') }}</dt><dd data-metric="inundation">{{ amount(result.depth?.inundatedAreaM2, 'm²') }}</dd>
          <dt>{{ t('最大水深', 'Maximum water depth') }}</dt><dd data-metric="depth">{{ amount(result.depth?.maxDepthM, 'm') }}</dd>
          <template v-if="result.depth">
            <dt>{{ t('水深覆盖率', 'Depth coverage') }}</dt><dd data-metric="depth-coverage">{{ percent.format(result.depth.coverage) }}</dd>
            <dt>{{ t('水深时刻', 'Depth timestamp') }}</dt><dd>{{ date.format(Date.parse(result.depth.sampledAt)) }}</dd>
          </template>
        </dl>
        <RouterLink :to="{ name: 'P12', query: { view: 'spatial', regionId: result.regionId, objectId: result.objectId, runId: result.runId } }">
          {{ t('查看运行与输入版本', 'View run and input versions') }}
        </RouterLink>
      </template>
      <p v-else :role="state === 'denied' || state === 'failed' ? 'alert' : 'status'">
        {{ state === 'loading' ? t('正在读取对象成果…', 'Loading object results…')
          : state === 'denied' ? t('当前会话无权读取这项成果。', 'This session cannot read this result.')
          : state === 'failed' ? t('成果读取失败。', 'Could not read results.')
          : t('当前对象暂无空间成果。', 'This object has no spatial results yet.') }}
        <ElButton v-if="state === 'failed'" size="small" @click="emit('retryResult')">{{ t('重试', 'Retry') }}</ElButton>
      </p>
    </template>
  </section>
</template>

<style scoped>
.spatial-details, .spatial-target-field, .spatial-selection { display: grid; gap: 6px; min-width: 0; }
.spatial-details { margin-bottom: 7px; }
.spatial-target-field { gap: 4px; }
.spatial-target-field > span, .spatial-selection code, dt { color: var(--muted); }
.spatial-selection { overflow-wrap: anywhere; }
dl { margin: 2px 0; display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.1fr); align-items: baseline; gap: 7px; }
dd { margin: 0; font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
p { margin: 0; }
</style>
