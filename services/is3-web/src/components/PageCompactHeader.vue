<script setup lang="ts">
import { computed } from 'vue'
import { useRoute } from 'vue-router'
import { domains, routes } from '../router/routes'
import { useWorkbench } from '../workbench/context'

const props = defineProps<{ title?: string; subtitle?: string }>()
const route = useRoute()
const { t, project } = useWorkbench()
const group = computed(() => domains.find(entry => entry.id === route.meta.domain))
const page = computed(() => routes.find(entry => entry.path === route.path))
const heading = computed(() => props.title ?? (page.value ? t(page.value.zh, page.value.en) : t('项目综合工作台', 'Project Workspace')))
</script>

<template>
  <header class="page-compact-header">
    <ElBreadcrumb v-if="group" separator="/">
      <ElBreadcrumbItem :to="{ path: '/' }">{{ project.projectName }}</ElBreadcrumbItem>
      <ElBreadcrumbItem>{{ t(group.zh, group.en) }}</ElBreadcrumbItem>
    </ElBreadcrumb>
    <h1>{{ heading }}</h1>
    <span v-if="subtitle" class="page-subtitle">{{ subtitle }}</span>
    <div id="is3-page-actions" class="is3-page-action-target"><slot name="actions" /></div>
  </header>
</template>

<style scoped>
.page-compact-header {
  min-height: 38px; height: auto; flex: 0 0 auto; display: flex; align-items: center; flex-wrap: wrap;
  gap: 4px 10px; padding: 0 14px; min-width: 0; background: var(--panel);
  border: 1px solid var(--line); border-radius: var(--radius); box-shadow: var(--card-shadow);
}
.page-compact-header h1 { flex-shrink: 0; margin: 0; font-size: 15px; line-height: 22px; font-weight: 600; }
.page-compact-header :deep(.el-breadcrumb) { flex-shrink: 1; min-width: 0; font-size: 12px; white-space: nowrap; overflow: hidden; }
.page-compact-header :deep(.el-breadcrumb__inner) { color: var(--muted); font-weight: 400; }
.page-subtitle { color: var(--muted); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.is3-page-action-target { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-left: auto; min-width: 0; max-width: 100%; }
@media (max-width: 770px) {
  .page-compact-header { height: auto; min-height: 38px; flex: 0 0 auto; flex-wrap: wrap; gap: 4px 8px; padding: 4px 8px; }
  .page-compact-header h1 { min-width: 0; flex-shrink: 1; overflow-wrap: anywhere; }
  .page-compact-header :deep(.el-breadcrumb) { max-width: 100%; }
  .page-subtitle { display: none; }
  .is3-page-action-target { min-width: 0; max-width: 100%; flex-wrap: wrap; }
  .is3-page-action-target:empty { display: none; }
  .is3-page-action-target :deep(.el-button + .el-button) { margin-inline-start: 0; }
}
</style>
