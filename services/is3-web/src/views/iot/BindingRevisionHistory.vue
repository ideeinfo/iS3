<script setup lang="ts">
import { ref, watch } from 'vue'
import { useWorkbench } from '../../workbench/context'
import type { components } from '../../generated/platform.openapi'
import type { LiveBinding } from './pointCatalog'

type Page = components['schemas']['BindingRevisionPage']
type Position = components['schemas']['BindingPosition']
const props = defineProps<{ binding: LiveBinding }>()
const { api, bearer, t } = useWorkbench()
const open = ref(false)
const items = ref<Page>({ items: [], total: 0 })
const offset = ref(0)
const size = 10
const busy = ref(false)
const failed = ref(false)
const retry = ref(0)
watch([bearer, open, () => props.binding.revision, offset, retry], async ([session], _, clean) => {
  const abort = new AbortController()
  clean(() => abort.abort())
  failed.value = false
  busy.value = false
  if (!open.value || !session) return
  busy.value = true
  try {
    const page = await api.json<Page>('/iot/twin-bindings/{bindingId}/revisions', {
      params: { bindingId: props.binding.bindingId }, query: { offset:offset.value, limit:size }, signal:abort.signal,
    })
    if (!abort.signal.aborted) items.value = page
  } catch { if (!abort.signal.aborted) failed.value=true }
  finally { if (!abort.signal.aborted) busy.value=false }
})
function position(p: Position) {
  return [p.pointId,p.elementId,[p.coordinate.e,p.coordinate.n,p.coordinate.u].join(' / '),p.coordinate.crs].join(' · ')
}
</script>
<template>
  <details class="binding-history" @toggle="open=($event.currentTarget as HTMLDetailsElement).open">
    <summary>{{ t('修订记录','Revision history') }} · r{{ binding.revision }}</summary>
    <p v-if="busy" role="status">{{ t('正在读取…','Loading…') }}</p>
    <ElButton v-else-if="failed" link @click="retry++">{{ t('读取失败，重试','Read failed. Retry') }}</ElButton>
    <template v-else>
      <p v-if="!items.total">{{ t('本绑定尚无变更记录。','No recorded changes for this binding.') }}</p>
      <article v-for="entry in items.items" :key="entry.revision">
        <strong>r{{ entry.revision }} · {{ entry.actor }}</strong> <time>{{ new Date(entry.occurredAt).toLocaleString() }}</time>
        <div v-if="entry.before">{{ t('原位置','Before') }} · {{ position(entry.before) }}</div>
        <div>{{ t('新位置','After') }} · {{ position(entry.after) }}</div>
      </article>
      <nav v-if="items.total>size"><ElButton size="small" :disabled="!offset" @click="offset-=size">{{ t('上一页','Previous') }}</ElButton>
        <ElButton size="small" :disabled="offset+size>=items.total" @click="offset+=size">{{ t('下一页','Next') }}</ElButton></nav>
    </template>
  </details>
</template>
<style scoped>
.binding-history { color:var(--text); font-size:var(--type-body); overflow-wrap:anywhere; }
summary { cursor:pointer; } article { padding:6px 0; border-top:1px solid var(--line); } time, article div { font-size:var(--type-meta); color:var(--muted); }
</style>
