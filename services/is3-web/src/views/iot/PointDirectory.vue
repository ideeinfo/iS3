<script setup lang="ts">
import { computed, useId, watch } from 'vue'
import { ChevronLeft, ChevronRight, LocateFixed, Search } from 'lucide-vue-next'
import { useWorkbench } from '../../workbench/context'
import type { DirectoryControls } from './measurementPage'
import type { PointDirectoryEntry } from './pointCatalog'

const props = defineProps<{
  entries: PointDirectoryEntry[]
  controls: DirectoryControls
  selected?: string
  loading?: boolean
  issue?: string
  disabled?: boolean
}>()
const emit = defineEmits<{ select: [id: string]; retry: [] }>()
const { t, locale } = useWorkbench()
const search = computed({ get: () => props.controls.filters.search, set: value => { props.controls.filters.search = value } })
const category = computed({ get: () => props.controls.filters.category, set: value => { props.controls.filters.category = value } })
const pages = computed(() => Math.max(1,Math.ceil(props.controls.total / props.controls.size)))
const id = useId()
const sorted = computed(() => {
  const compare = new Intl.Collator(locale.value, { numeric: true, sensitivity: 'base' }).compare
  return [...props.entries].sort((a, b) => compare(a.category, b.category) || compare(a.id, b.id))
})
const categories = computed(() => Array.from(new Set([...props.controls.categories, ...sorted.value.map(entry => entry.category)])))
const groups = computed(() => categories.value.flatMap(label => {
  const query = search.value.trim().toLocaleLowerCase()
  if (category.value && category.value !== label) return []
  const rows = sorted.value.filter(entry => entry.category === label &&
    [entry.id, entry.name, entry.category, entry.context].some(value => value?.toLocaleLowerCase().includes(query)))
  return rows.length ? [{ label, rows }] : []
}))

watch(() => props.selected, selected => {
  if (selected && (search.value || category.value) && !groups.value.some(group => group.rows.some(row => row.id === selected))) reset()
})

function reset() {
  search.value = ''
  category.value = ''
}
</script>

<template>
  <div class="point-directory" :aria-busy="loading" :data-catalog-ready="controls.initialized">
    <div class="directory-filters">
      <ElInput v-model="search" :prefix-icon="Search" clearable size="small" data-testid="point-search"
        :aria-label="t('搜索测点编号或名称', 'Search point IDs or names')" :placeholder="t('搜索编号或名称', 'Search by ID or name')"
        :disabled="disabled" aria-autocomplete="none" />
      <ElSelect v-if="categories.length > 1" v-model="category" size="small" data-testid="point-category"
        :empty-values="[null, undefined]" :aria-label="t('测点分类', 'Point category')">
        <ElOption value="" :label="t('全部分类', 'All categories')" />
        <ElOption v-for="label in categories" :key="label" :value="label" :label="label" />
      </ElSelect>
    </div>
    <div v-if="issue" class="directory-message" role="status">
      <span>{{ issue }}</span>
      <ElButton size="small" link type="primary" :disabled="loading" :aria-label="t('重新读取测点', 'Reload measurement points')"
        @click="emit('retry')">{{ t('重试', 'Retry') }}</ElButton>
    </div>
    <p v-if="loading && (!controls.initialized || !groups.length)" class="directory-message" role="status">{{ t('正在读取测点…', 'Loading points…') }}</p>
    <template v-else-if="(search || category) && !groups.length">
      <p class="directory-message" role="status">{{ t('没有匹配的测点。', 'No matching points.') }}</p>
      <ElButton size="small" link type="primary" @click="reset">{{ t('清除筛选', 'Clear filters') }}</ElButton>
    </template>
    <p v-else-if="!entries.length && !issue" class="directory-message" role="status">
      {{ t('本工程暂无测点。', 'No registered points in this project.') }}
    </p>
    <div v-else class="directory-list">
      <section v-for="(group, index) in groups" :key="group.label" :aria-labelledby="id + '-' + index">
        <h3 :id="id + '-' + index"><span data-is3-source-label>{{ group.label }}</span><span>{{ group.rows.length }}</span></h3>
        <ul>
          <li v-for="entry in group.rows" :key="entry.id">
            <button type="button" :data-testid="entry.testId || 'point-row-' + entry.id" :disabled="disabled"
              :aria-pressed="selected === entry.id" :data-rgb="entry.color" :title="entry.context" @click="emit('select', entry.id)">
              <span class="directory-name" data-is3-source-label><strong>{{ entry.id }}</strong>
                <span v-if="entry.name && entry.name !== entry.id">{{ entry.name }}</span></span>
              <span v-if="entry.reading || entry.badge || entry.color" class="directory-reading" :class="{ 'with-dot': entry.color }">
                <i v-if="entry.color" aria-hidden="true" :style="{ backgroundColor: entry.color }" />
                <span>{{ entry.reading || entry.badge }}</span>
              </span>
              <LocateFixed v-else-if="entry.locatable" :size="14" class="location-icon" aria-hidden="true" />
            </button>
          </li>
        </ul>
      </section>
    </div>
    <nav v-if="pages > 1" class="directory-pages" :aria-label="t('测点分页','Measurement point pages')">
      <ElButton size="small" :icon="ChevronLeft" :disabled="controls.filters.page <= 1" :aria-label="t('上一页','Previous page')" @click="controls.filters.page--" />
      <span>{{ controls.filters.page }} / {{ pages }} · {{ controls.total }}</span>
      <ElButton size="small" :icon="ChevronRight" :disabled="controls.filters.page >= pages" :aria-label="t('下一页','Next page')" @click="controls.filters.page++" />
    </nav>
  </div>
</template>

<style scoped>
.point-directory { display: flex; flex-direction: column; gap: 5px; min-width: 0; font-size: var(--type-body); }
.directory-pages { display:flex; justify-content:space-between; align-items:center; gap:6px; color:var(--muted); font-size:var(--type-meta); }
.directory-filters { display: grid; gap: 5px; }
.directory-list { flex: 1 1 auto; min-height: 0; overflow-y: auto; overscroll-behavior: contain; scrollbar-width: thin; }
.directory-list h3 {
  display: flex; align-items: baseline; justify-content: space-between; gap: 6px;
  margin: 5px 0 2px; padding: 0 5px; color: var(--muted); font-size: var(--type-meta); font-weight: 600;
}
.directory-list h3 span:first-child { min-width: 0; overflow-wrap: anywhere; }
.directory-list ul { list-style: none; margin: 0; padding: 0; }
.directory-list li + li { margin-block-start: 2px; }
.directory-list button {
  display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: center; gap: 6px;
  min-height: 36px; width: 100%; padding: 4px 5px; border: 1px solid transparent; border-radius: 5px;
  color: var(--text); background: transparent; font: inherit; text-align: start; cursor: pointer;
}
.directory-list button:hover { background: var(--panel-raised); }
.directory-list button:focus-visible { outline: 2px solid var(--focus); outline-offset: -2px; }
.directory-list button[aria-pressed='true'] { color: var(--accent); background: var(--accent-soft); border-color: var(--line); }
.directory-list button:disabled { cursor: default; color: var(--disabled-text); }
.directory-name { display: flex; flex-wrap: wrap; align-items: baseline; gap: 1px 6px; min-width: 0; overflow-wrap: anywhere; }
.directory-name strong { font-weight: 600; }
.directory-name > span, .directory-reading, .directory-message, .location-icon { color: var(--muted); font-size: var(--type-meta); }
.directory-reading { display: flex; align-items: center; justify-content: flex-end; gap: 4px; max-width: 9em; text-align: end;
  font-variant-numeric: tabular-nums; overflow-wrap: anywhere; }
.directory-reading i { width: 8px; height: 8px; border-radius: 2px; flex: none; }
.directory-message { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 4px; margin: 4px 0; }
@media (pointer: coarse) { .directory-list button { min-height: 44px; } }
</style>
