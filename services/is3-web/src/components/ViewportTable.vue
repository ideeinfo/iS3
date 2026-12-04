<script setup lang="ts">
import { onMounted, onBeforeUnmount, ref, useTemplateRef, watch } from 'vue'
import { ElTable } from 'element-plus'

defineOptions({ inheritAttrs: false })
const props = defineProps<{ fill?: boolean }>()
const table = useTemplateRef<{ $el: HTMLElement }>('table')
const available = ref<number>()
const fill = ref(false)
let observer: ResizeObserver | undefined
let frame = 0

function measure() {
  const el: HTMLElement | undefined = table.value?.$el
  if (!el?.isConnected || !el.getClientRects().length) return
  const area = el.closest<HTMLElement>('.el-drawer__body, .el-dialog__body, .shell-main')
  if (!area) return
  const bounds = area.getBoundingClientRect()
  const bottom = Math.min(window.innerHeight, bounds.bottom)
  const top = el.getBoundingClientRect().top + area.scrollTop
  let trailing = parseFloat(getComputedStyle(area).paddingBottom) || 0
  const pager = el.nextElementSibling
  if (pager?.classList.contains('el-pagination')) {
    const style = getComputedStyle(pager)
    trailing += pager.getBoundingClientRect().height + (parseFloat(style.marginTop) || 0)
      + (parseFloat(getComputedStyle(el.parentElement!).rowGap) || 0)
  }
  const panel = el.closest<HTMLElement>('.el-card__body, .case-panel, .is3-panel, .panel')
  if (panel && area.contains(panel)) trailing += parseFloat(getComputedStyle(panel).paddingBottom) || 0
  // Lower panels scroll into view with the outer page. Size their table for that reading position.
  const areaHeight = bottom - bounds.top
  const panelInset = panel ? el.getBoundingClientRect().top - panel.getBoundingClientRect().top : 0
  const readingTop = Math.min(top, bounds.top + Math.max(0.48 * areaHeight, Math.min(panelInset + 16, 0.65 * areaHeight)))
  const floor = Math.min(220, Math.max(112, (bottom - bounds.top) * 0.35))
  available.value = Math.max(Math.round(floor), Math.floor(bottom - readingTop - trailing - 2))
  fill.value = !!props.fill && window.innerWidth > 900 && top <= bounds.top + areaHeight * 0.65
}
function schedule() {
  cancelAnimationFrame(frame)
  frame = requestAnimationFrame(measure)
}
onMounted(() => {
  const el = table.value?.$el as HTMLElement | undefined
  if (!el) return
  observer = new ResizeObserver(schedule)
  // Observe upstream toolbars and permission notices as well as the containing split.
  for (let node: HTMLElement | null = el; node; node = node.parentElement) {
    for (let prev = node.previousElementSibling; prev; prev = prev.previousElementSibling) observer.observe(prev)
    if (node !== el) observer.observe(node)
    if (node.matches('.shell-main,.el-drawer,.el-dialog')) break
  }
  if (el.nextElementSibling) observer.observe(el.nextElementSibling)
  window.addEventListener('resize', schedule)
  schedule()
})
watch(() => props.fill, schedule)
onBeforeUnmount(() => { observer?.disconnect(); window.removeEventListener('resize', schedule); cancelAnimationFrame(frame) })
</script>

<template>
  <ElTable ref="table" v-bind="$attrs" class="viewport-table"
    :style="{ height: fill && available ? available + 'px' : undefined }" :max-height="available">
    <slot />
  </ElTable>
</template>
