<script setup lang="ts">
import { PanelLeftClose, PanelLeftOpen, PanelRightClose, PanelRightOpen } from 'lucide-vue-next'
import { useId } from 'vue'
import { useWorkbench } from '../workbench/context'

withDefaults(defineProps<{ title: string; side?: 'left' | 'right' }>(), { side: 'left' })
const collapsed = defineModel<boolean>('collapsed', { default: false })
const id = useId()
const { t } = useWorkbench()
</script>

<template>
  <aside class="floating-glass-wing" :class="[`wing-${side}`, { collapsed }]" :aria-label="title">
    <header>
      <strong>{{ title }}</strong>
      <ElButton size="small" text :aria-label="collapsed ? t('展开面板', 'Expand panel') : t('收起面板', 'Collapse panel')"
        :aria-controls="id" :aria-expanded="!collapsed" @click="collapsed = !collapsed">
        <component :is="side === 'left' ? (collapsed ? PanelLeftOpen : PanelLeftClose) : (collapsed ? PanelRightOpen : PanelRightClose)" :size="15" />
      </ElButton>
    </header>
    <div v-show="!collapsed" :id="id" class="wing-body"><slot /></div>
  </aside>
</template>

<style scoped>
.floating-glass-wing {
  position: absolute; inset-block-start: var(--scene-edge); z-index: 3; width: min(280px, 34%); max-height: calc(100% - 2 * var(--scene-edge));
  display: flex; flex-direction: column; border: 1px solid var(--line); border-radius: 7px;
  background: var(--scene-panel-surface); backdrop-filter: blur(10px);
  box-shadow: 0 4px 16px rgb(0 0 0 / 12%); overflow: hidden;
}
.wing-left { inset-inline-start: var(--scene-edge); }
.wing-right { inset-inline-end: var(--scene-edge); }
.floating-glass-wing.collapsed { width: fit-content; max-width: min(200px, 34%); }
.floating-glass-wing header { min-height: 34px; padding: 3px 8px 3px 11px; display: flex; align-items: center; justify-content: space-between; gap: 7px; }
.floating-glass-wing header strong { min-width: 0; font-size: var(--type-panel); font-weight: 600; overflow-wrap: anywhere; }
.floating-glass-wing header > .el-button { flex: none; }
.wing-body { min-height: 0; min-width: 0; padding: 4px 11px 11px; overflow: auto; overscroll-behavior: contain; }
</style>
