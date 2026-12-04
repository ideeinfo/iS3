<script setup lang="ts">
import type { components } from '../generated/platform.openapi'
import { assetLabel } from '../views/projects/projectCatalog'
import { useWorkbench } from '../workbench/context'
import { useClientList } from '../workbench/useClientList'

type File = components['schemas']['FileMeta']
type FileEntry = components['schemas']['Manifest']['files'][number]
const props = defineProps<{ files: FileEntry[] }>()
defineSlots<{ actions?(props: { file: File; fileName: string }): unknown }>()
const { t } = useWorkbench()
const filename = (row: FileEntry) => assetLabel({ assetId:row.file.assetId, fileName:row.fileName })
const { query, page, pageSize, items, total, sortBy } = useClientList(() => props.files, {
  text: row => [row.file.assetId, filename(row), row.file.sha256],
  sortFields: {
    'file.assetId': row => row.file.assetId,
    name: filename,
    size: row => row.file.byteSize,
  },
})
</script>

<template>
  <ElInput v-model="query" clearable class="file-search" data-testid="manifest-file-search"
    :placeholder="t('搜索成果文件', 'Search result files')" :aria-label="t('搜索成果文件', 'Search result files')" />
  <ElTable :data="items" size="small" @sort-change="sortBy"
    :aria-label="t('成果文件', 'Result files')"
    :empty-text="query.trim() ? t('没有匹配的成果文件。', 'No matching result files.') : t('清单没有文件。', 'This manifest contains no files.')">
    <ElTableColumn prop="file.assetId" :label="t('资产', 'Asset')" min-width="100" sortable="custom" />
    <ElTableColumn prop="name" :label="t('受控文件', 'Controlled file')" min-width="180" sortable="custom">
      <template #default="{ row }">{{ filename(row) }}</template>
    </ElTableColumn>
    <ElTableColumn v-if="$slots.actions" prop="size" :label="t('大小', 'Size')" min-width="100" sortable="custom">
      <template #default="{ row }"><code>{{ row.file.byteSize }} B</code></template>
    </ElTableColumn>
    <ElTableColumn label="SHA-256" min-width="280" show-overflow-tooltip>
      <template #default="{ row }"><code>{{ row.file.sha256 }}</code></template>
    </ElTableColumn>
    <ElTableColumn v-if="$slots.actions" :label="t('操作', 'Actions')" min-width="135">
      <template #default="{ row }"><slot name="actions" :file="row.file" :file-name="filename(row)" /></template>
    </ElTableColumn>
  </ElTable>
  <ElPagination v-model:current-page="page" v-model:page-size="pageSize" :page-sizes="[10, 20, 50]"
    :total="total" :pager-count="5" layout="total, sizes, prev, pager, next" small class="file-pagination"
    :aria-label="t('成果文件分页', 'Result file pagination')" data-testid="manifest-file-pagination" />
</template>

<style scoped>
.file-search { width: 100%; max-width: 360px; }
.file-pagination { flex-wrap: wrap; }
</style>
