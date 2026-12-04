<script setup lang="ts">
import { nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import type { EChartsCoreOption, EChartsType } from 'echarts'
import { useWorkbench } from '../workbench/context'

const props = defineProps<{ option: EChartsCoreOption; label: string; height?: number }>()
const { theme } = useWorkbench()
const host = ref<HTMLElement>()
const palette = ref<string[]>([])
let chart: EChartsType | undefined
let observer: ResizeObserver | undefined

function update() {
  if (!chart) return
  const styles = getComputedStyle(document.documentElement)
  const value = (token: string) => styles.getPropertyValue(token).trim()
  palette.value = ['--accent', '--success', '--warning', '--danger'].map(value)
  chart.setOption({ ...props.option, color: palette.value, textStyle: { color: value('--text'), ...props.option.textStyle },
    backgroundColor: 'transparent' }, { lazyUpdate: false })
}

onMounted(async () => {
  const charts = await import('echarts')
  if (!host.value) return
  chart = charts.init(host.value, undefined, { renderer: 'canvas' })
  observer = new ResizeObserver(() => chart?.resize())
  observer.observe(host.value)
  update()
})
watch([() => props.option, theme], async () => { await nextTick(); update() }, { deep: true })
onUnmounted(() => { observer?.disconnect(); chart?.dispose(); chart = undefined })
</script>

<template>
  <div ref="host" role="img" :aria-label="label" data-is3-chart
    :data-theme-palette="palette.join(',')" :style="{ height: `${height ?? 240}px`, width: '100%' }"></div>
</template>
