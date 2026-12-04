import { computed, reactive, ref, shallowRef, watch } from 'vue'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'

type Page = components['schemas']['MeasurementPointPage']
export type CatalogPoint = Page['items'][number]
export const pointPageSize = 40

export function useMeasurementPage() {
  const { api, bearer, project, locale, t } = useWorkbench()
  const filters = reactive({ search: '', category: '', page: 1 })
  const data = shallowRef<Page>({ items: [], total: 0, categories: [] })
  const complete = shallowRef<Page>()
  const previous = shallowRef<CatalogPoint[]>([])
  const hints = shallowRef<Page['searchHints']>()
  const recent = new Map<string, Page>()
  const initialized = ref(false)
  const loading = ref(false)
  const error = ref('')
  const generation = ref(0)

  const scope = [bearer, () => project.currentProjectId, () => project.site, () => project.setupState?.generation, locale, generation] as const
  watch(scope, () => {
    Object.assign(filters, { search: '', category: '', page: 1 })
    data.value = { items: [], total: 0, categories: [] }
    complete.value = undefined
    initialized.value = false
    previous.value = []
    hints.value = undefined
    recent.clear()
  }, { flush: 'sync' })
  watch([() => filters.search, () => filters.category], () => { filters.page = 1 }, { flush: 'sync' })
  watch([...scope, () => filters.search,
    () => filters.category, () => filters.page], async ([session], _, onCleanup) => {
    const request = new AbortController()
    onCleanup(() => request.abort())
    error.value = ''
    loading.value = false
    if (!session) return
    const q = filters.search.trim()
    const offset = (filters.page - 1) * pointPageSize
    if (complete.value) {
      const needle = q.toLocaleLowerCase()
      const items = complete.value.items.filter(p => (!filters.category || p.category === filters.category) &&
        [p.objectId, p.name, p.category, p.parentName, p.channel].some(v => v?.toLocaleLowerCase().includes(needle)))
      data.value = { items: items.slice(offset, offset + pointPageSize), total: items.length, categories: complete.value.categories }
      return
    }
    const key = JSON.stringify([q,filters.category,offset])
    const cached = recent.get(key)
    if (cached) {
      previous.value = data.value.items
      data.value = cached
      return
    }
    if (q && hints.value) {
      const needle = q.toLocaleLowerCase()
      const matches = hints.value.filter(h => (!filters.category || h.category === filters.category) &&
        [h.objectId, h.name, h.category].some(value => value.toLocaleLowerCase().includes(needle)))
      previous.value = data.value.items
      data.value = { items: matches.slice(offset, offset + pointPageSize), total: matches.length, categories: data.value.categories }
    }
    loading.value = true
    try {
      const page = await api.json<Page>('/measurement-points', { signal: request.signal,
        query: { q, category: filters.category, language: locale.value, site: project.site, offset, limit: pointPageSize } })
      if (request.signal.aborted) return
      if (!Array.isArray(page.items) || !Array.isArray(page.categories)) throw new Error('Invalid measurement page')
      if (!q && !filters.category && !offset && page.total <= pointPageSize) complete.value = page
      initialized.value = true
      if (page.searchHints) hints.value = page.searchHints
      const verified = { items: page.items, total: page.total, categories: page.categories }
      if (recent.size >= 12) recent.delete(recent.keys().next().value!)
      recent.set(key, verified)
      previous.value = data.value.items
      data.value = verified
      if (offset && offset >= page.total) filters.page = Math.max(1, Math.ceil(page.total / pointPageSize))
    } catch {
      if (!request.signal.aborted) {
        data.value = { items: [], total: 0, categories: data.value.categories }
        error.value = t('测点台账读取失败。', 'Point catalog could not be loaded.')
      }
    } finally { if (!request.signal.aborted) loading.value = false }
  }, { immediate: true })
  const controls = computed(() => ({ filters, total: data.value.total, categories: data.value.categories, size: pointPageSize, initialized: initialized.value }))
  const known = computed(() => complete.value?.items ?? [...new Map([...previous.value, ...data.value.items].map(p => [p.objectId, p])).values()])
  const ids = computed(() => {
    const entries = hints.value ?? complete.value?.items
    return entries && new Set(entries.map(row => row.objectId))
  })
  return { data, known, ids, controls, loading, error, reload: () => { generation.value++ } }
}

export type DirectoryControls = ReturnType<typeof useMeasurementPage>['controls']['value']
