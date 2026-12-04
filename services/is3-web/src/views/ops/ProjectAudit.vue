<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, ref, watch } from 'vue'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
type Page = components['schemas']['ProjectAuditPage']
const { api, auth, bearer, project, t } = useWorkbench()
const allowed = computed(() => ['data','integrator'].includes(auth.session?.role ?? ''))
const actor = ref(''), action = ref(''), from = ref(''), to = ref('')
const page = ref(1), size = 20, retry = ref(0)
const result = ref<Page>({ items:[],total:0 })
const pending = ref(false), issue=ref('')
const actions = computed(() => [
  ['publishProjectSetup',t('发布配置','Publish setup')], ['rollbackProjectSetup',t('切回修订','Restore revision')],
  ['unifyIotTwinBinding',t('绑定变更','Binding change')],
])
watch([actor, action, from, to, bearer, () => project.currentProjectId],()=>{page.value=1},{flush:'sync'})
watch([bearer, allowed, () => project.currentProjectId, actor, action, from, to, page, retry], async (_,__,clean) => {
  const abort=new AbortController()
  clean(()=>abort.abort())
  result.value={items:[],total:0}
  pending.value=false
  issue.value=''
  if (!allowed.value || !bearer.value) return
  if (from.value && to.value && from.value > to.value) { issue.value=t('起始时间晚于结束时间。','Start is after the end time.');return }
  pending.value=true
  try {
    const data=await api.json<Page>('/project-audit-events',{signal:abort.signal,query:{
      actor:actor.value.trim(),action:action.value,from:from.value?new Date(from.value).toISOString():undefined,
      to:to.value?new Date(to.value).toISOString():undefined,offset:(page.value-1)*size,limit:size,
    }})
    if (!abort.signal.aborted) result.value=data
  } catch { if (!abort.signal.aborted) issue.value=t('审计记录读取失败。','Could not read the audit log.') }
  finally { if (!abort.signal.aborted) pending.value=false }
},{ immediate:true })
</script>
<template>
  <ElCard shadow="never" data-testid="project-audit">
    <template #header><div class="panel-title"><h2>{{ t('工程审计','Project audit') }}</h2></div></template>
    <p v-if="!allowed">{{ t('工程审计需要系统集成师或数据管理员岗位。','Project audit requires the System Integrator or Data Administrator role.') }}</p>
    <template v-else>
      <div class="audit-filters">
        <ElInput v-model="actor" clearable :aria-label="t('操作者','Actor')" :placeholder="t('操作者','Actor')" data-testid="audit-actor" />
        <ElSelect v-model="action" clearable :aria-label="t('动作','Action')" :placeholder="t('全部动作','All actions')">
          <ElOption v-for="[value,label] in actions" :key="value" :value="value" :label="label" />
        </ElSelect>
        <label>{{ t('起始时间','From') }}<input v-model="from" type="datetime-local" /></label>
        <label>{{ t('结束时间','To') }}<input v-model="to" type="datetime-local" /></label>
        <ElButton :loading="pending" @click="retry++">{{ t('刷新','Refresh') }}</ElButton>
      </div>
      <p v-if="issue" role="alert">{{ issue }}</p>
      <ViewportTable v-else :data="result.items" :aria-busy="pending" :empty-text="pending?t('正在读取…','Loading…'):t('没有匹配的审计记录。','No matching audit records.')">
        <ElTableColumn :label="t('时间','Time')+' UTC'" min-width="160"><template #default="{row}">{{ new Date(row.occurredAt).toISOString() }}</template></ElTableColumn>
        <ElTableColumn prop="actor" :label="t('操作者','Actor')" min-width="125"/>
        <ElTableColumn :label="t('动作','Action')" min-width="100"><template #default="{row}">{{ actions.find(item=>item[0]===row.action)?.[1] }}</template></ElTableColumn>
        <ElTableColumn prop="target" :label="t('对象','Object')" min-width="145"/>
        <ElTableColumn :label="t('修订','Revision')" min-width="115"><template #default="{row}">{{ [row.previousRevision,row.revision].filter(Boolean).join(' → ') }}</template></ElTableColumn>
      </ViewportTable>
      <ElPagination v-if="result.total>size" v-model:current-page="page" :page-size="size" :total="result.total" layout="prev, pager, next" />
    </template>
  </ElCard>
</template>
<style scoped>
.audit-filters { display:flex; flex-wrap:wrap; align-items:center; gap:8px; margin-block-end:8px; }
.audit-filters :is(.el-input,.el-select) { width:min(100%,12em); }
label { display:inline-flex; flex-wrap:wrap; gap:4px; align-items:center; color:var(--muted); font-size:var(--type-meta); }
label input { max-width:100%; padding:4px; color:var(--text); border:1px solid var(--line); border-radius:4px; background:var(--panel); font:inherit; }
</style>
