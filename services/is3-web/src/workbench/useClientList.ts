import { computed, ref, toValue, watch, type MaybeRefOrGetter } from 'vue'

type ListValue = string | number | null | undefined
type SortOrder = 'ascending' | 'descending'
type ListSort = { prop: string; order: SortOrder }
type ListOptions<Row> = {
  text: (row: Row) => readonly ListValue[]
  sortFields: Record<string, (row: Row) => ListValue>
  pageSize?: number
  defaultSort?: ListSort
}

const collator = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' })
const normalize = (value: ListValue) => String(value ?? '').normalize('NFKC').toLowerCase()

export function useClientList<Row>(source: MaybeRefOrGetter<readonly Row[]>, options: ListOptions<Row>) {
  const query = ref('')
  const page = ref(1)
  const pageSize = ref(options.pageSize ?? 10)
  const sort = ref<ListSort | undefined>(options.defaultSort)

  const matches = computed(() => {
    const rows = toValue(source)
    const terms = normalize(query.value).trim().split(/\s+/).filter(Boolean)
    const filtered = terms.length ? rows.filter(row => {
      const value = options.text(row).map(normalize).join(' ')
      return terms.every(term => value.includes(term))
    }) : rows
    const selection = sort.value
    const field = selection && options.sortFields[selection.prop]
    if (!selection || !field) return filtered
    const factor = selection.order === 'ascending' ? 1 : -1
    return [...filtered].sort((a, b) => {
      const left = field(a)
      const right = field(b)
      if (left == null) return right == null ? 0 : 1
      if (right == null) return -1
      return factor * (typeof left === 'number' && typeof right === 'number'
        ? left - right : collator.compare(String(left), String(right)))
    })
  })
  const total = computed(() => matches.value.length)
  const pageCount = computed(() => Math.max(1, Math.ceil(total.value / pageSize.value)))
  const items = computed(() => {
    const offset = (Math.min(page.value, pageCount.value) - 1) * pageSize.value
    return matches.value.slice(offset, offset + pageSize.value)
  })

  watch([query, pageSize], () => { page.value = 1 }, { flush: 'sync' })
  watch(pageCount, count => { page.value = Math.min(page.value, count) }, { flush: 'sync' })

  function sortBy({ prop, order }: { prop?: string | null; order?: SortOrder | null }) {
    sort.value = prop && order && Object.hasOwn(options.sortFields, prop) ? { prop, order } : options.defaultSort
    page.value = 1
  }

  function reset() {
    query.value = ''
    sort.value = options.defaultSort
    page.value = 1
  }

  return { query, page, pageSize, items, total, sortBy, reset }
}
