<script setup lang="ts">
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElAlert, ElButton, ElCard, ElOption, ElSelect, ElTag } from 'element-plus'
import { useWorkbench } from '../../workbench/context'
import type { ListedObject } from './projectCatalog'
import { columns, deliveryRows, inspectDelivery, tables, type DeliveryKind, type TableKey } from './deliveryTables'
import { prepareDelivery, publishDelivery } from './deliveryPublication'

const props = defineProps<{ objects: ListedObject[] }>()
const emit = defineEmits<{ registered: [] }>()
const { api, auth, project, t } = useWorkbench()
const active = computed(() => project.activeProject)
const expanded = ref(false)
const current = ref<DeliveryKind | 'water'>('water')
const inputs = shallowRef<Record<string,File>>({})
const preview = shallowRef<Awaited<ReturnType<typeof prepareDelivery>>>()
const pending = ref(false)
const message = ref('')
const done = ref('')
const progress = ref(0)
const abort = new AbortController()
onBeforeUnmount(() => abort.abort())
const tasks = computed(() => [
  [t('登记对象与模型','Objects and models'),'P05','project_admin',t('工程与数据管理员','Project administrator')],
  [t('试采与激活','Sample and activate'),'P08','iot_engineer',t('物联接入工程师','IoT engineer')],
  [t('历史补录','Import history'),'P10','project_admin',t('工程管理员或物联接入工程师','Project admin or IoT engineer')],
  [t('提交分析','Run analysis'),current.value === 'water' ? 'P16' : 'P12','operator',t('业务运行员','Operator')],
  [t('核对场景','Review scene'),'P16','project_admin',t('工程与数据管理员','Project administrator')],
  [t('驾驶舱回读','Cockpit readback'),'P17','viewer',t('只读巡检员','Viewer')],
])
function roleHint(role: string, index:number) {
  const session = auth.session
  const required = index === 2 ? ['project_admin','iot_engineer'] : [role]
  if (!session) return ''
  if (required.includes(session.role)) return t('当前岗位','Active role')
  return session.allowedRoles.some(r => required.includes(r))
    ? role === 'viewer' ? t('已有读权限','Read access') : t('顶栏切换','Switch in header')
    : t('请联系管理员授权','Request access')
}
const labels = computed<Record<string,string>>(() => ({
  gauges:t('裂缝测点与读数','Crack gauges'), mesh:t('节点映射','Node mapping'), displacement:t('两期位移成果','Two displacement phases'),
  buildings:t('建筑面积与年电量','Building area and annual kWh'), meters:t('楼层与分表','Floors and meters'), readings:t('区间用电量','Interval electricity'),
  primary:t('装配模型','Assembly model'), structure:t('结构原模型','Structure'), sensors:t('测点模型','Gauge model'),
}))
const keys = computed(() => current.value === 'water' ? [] :
  [...tables[current.value], 'primary','structure', ...(current.value === 'bridge' ? ['sensors'] : [])])
const isTable = (key:string):key is TableKey => Object.hasOwn(columns, key)
const allowed = computed(() => auth.session?.role === 'project_admin' && !active.value?.isProtected
  && active.value?.status !== 'archived' && project.setupState?.generation === 0)
function invalidate() { preview.value = undefined; message.value = ''; progress.value = 0 }
watch(current, () => { inputs.value = {}; invalidate() })
function choose(key:string, e:Event) {
  const file = (e.target as HTMLInputElement).files?.[0]
  if (!file) return
  invalidate()
  inputs.value = { ...inputs.value, [key]:file }
}
function template(key:TableKey) {
  const url = URL.createObjectURL(new Blob(['\uFEFF' + columns[key] + '\r\n'],{type:'text/csv;charset=utf-8'}))
  const link = document.createElement('a')
  link.href=url
  link.download=key + '.csv'
  link.click()
  setTimeout(() => URL.revokeObjectURL(url),0)
}
async function validate() {
  if (!active.value || current.value === 'water' || !allowed.value || pending.value) return
  invalidate()
  pending.value = true
  const kind = current.value
  try {
    const rows:Partial<Record<TableKey,Record<string,string>[]>> = {}
    for (const key of tables[kind]) rows[key] = await deliveryRows(inputs.value[key],key,t)
    const data = inspectDelivery(kind,props.objects,rows,t)
    const result = await prepareDelivery(active.value,data,inputs.value,t)
    if (!abort.signal.aborted) preview.value = result
  } catch (e) {
    if (!abort.signal.aborted) message.value = e instanceof Error && e.message !== 'INVALID_FLOOD_FRAME_TABLE'
      ? e.message : t('请检查 CSV / Excel 表格及 2 MiB 限额。','Check the CSV / Excel file and 2 MiB limit.')
  } finally { pending.value = false }
}
async function publish() {
  if (!preview.value || pending.value || !allowed.value) return
  pending.value = true
  progress.value = 0
  message.value = ''
  try {
    await publishDelivery(api,preview.value,abort.signal, n => progress.value = n,t)
    done.value = preview.value.version
    await project.reloadSetup()
  } catch (e) {
    if (!abort.signal.aborted) message.value = (e instanceof Error ? e.message : '') +
      t(' · 已登记的原件可复用，刷新后重新预检。',' · Registered assets can be reused. Refresh and validate again.')
  } finally { pending.value = false; emit('registered') }
}
</script>
<template>
  <ElCard v-if="active" shadow="never" data-testid="project-delivery">
    <template #header><div class="delivery-line">
      <strong>{{ t('工程交付步骤','Project delivery') }}</strong>
      <ElButton size="small" :aria-expanded="expanded" @click="expanded = !expanded" data-testid="delivery-toggle">
        {{ expanded ? t('收起','Collapse') : t('查看岗位与业务模板','Roles and business templates') }}
      </ElButton>
    </div></template>
    <div v-if="expanded" class="delivery-body">
      <ElSelect v-model="current" :disabled="pending" style="max-width:320px" data-testid="delivery-kind" :aria-label="t('工程类型','Project type')">
        <ElOption value="water" :label="t('香港沙田防洪','Sha Tin flood protection')" />
        <ElOption value="bridge" :label="t('城市桥梁监测','Bridge monitoring')" />
        <ElOption value="energy" :label="t('四平路建筑能耗','Campus building energy')" />
      </ElSelect>
      <nav class="delivery-nav">
        <RouterLink v-for="([label,page,role,who],i) in tasks" :key="page+i" :to="{name:page}">
          <strong>0{{ i+1 }}　{{ label }}</strong><small>{{ who }}</small><small>{{ roleHint(role,i) }}</small>
        </RouterLink>
      </nav>
      <p v-if="current === 'water'">{{ t('请用下方的在线取数和防洪配置表单，补录时在数据查看中按当前测点下载模板。','Use the online sources and flood setup below. Download a template for each point in Observations.') }}</p>
      <ElAlert v-else-if="done" type="success" :closable="false" data-testid="delivery-done"
        :title="t('工程配置已发布，请切换业务运行员提交分析。','Setup published. Switch to operator and run analysis.') + ' · ' + done" />
      <ElAlert v-else-if="!allowed" type="info" :closable="false" :title="t('首次配置仅限未发布的非保护工程，由工程与数据管理员操作。','First setup requires a project administrator and an unpublished, unprotected project.')" />
      <template v-else>
        <h3>{{ t('从业务模板配置工程','Set up from business tables') }}</h3>
        <p>{{ t('先登记台账。每张表使用 CSV 或 Excel 首个工作表，最多 2 MiB。确认发布时登记原件、服务端生成清单，保留独立草稿。','Register the objects first. Use CSV or the first Excel sheet, up to 2 MiB each. Publishing registers files, generates manifests on the server and keeps independent drafts.') }}</p>
        <p>{{ current === 'bridge' ? t('位移填写毫米，期次为 base 和 recompute，节点正方向为 up 或 down。','Use mm, base and recompute phases, and up or down for direction.') :
          t('最新年度的年电量除以面积得到强度。区间电量填 Wh，按上海自然日分表汇总，空白计缺测。','Intensity is annual kWh per m² for the latest year. Enter interval Wh. Daily totals use Shanghai time. Blanks are missing.') }}</p>
        <div v-for="key in keys" :key="current + key" class="delivery-line delivery-file">
          <label :for="'delivery-'+key">{{ labels[key] }}</label>
          <ElButton v-if="isTable(key)" size="small" @click="template(key)">{{ t('CSV 模板','CSV template') }}</ElButton>
          <small v-else>{{ key === 'primary' ? 'GLB / glTF' : 'FBX' }}</small>
          <input :id="'delivery-'+key" :data-testid="'delivery-'+key" type="file" :disabled="pending" @change="choose(key,$event)"
            :accept="isTable(key)?'.csv,.xlsx':key === 'primary'?'.glb,.gltf':'.fbx'">
        </div>
        <ElAlert v-if="message" type="error" :closable="false" :title="message" data-testid="delivery-error" />
        <div v-if="preview" data-testid="delivery-preview" role="status">
          <ElTag type="success">{{ t('预检通过','Validated') }}</ElTag>　{{ preview.files.length + preview.outputs.length }} {{ t('份原件与派生成果','source and generated files') }}
          <p>{{ preview.data.metrics.map(m => m.name + ' ' + Number(m.value.toFixed(4))).join(' · ') }} {{ current === 'bridge' ? 'mm' : 'kWh/m²' }}</p>
          <p v-if="preview.data.mesh">{{ t('节点','Node') }} {{ preview.data.mesh.node }} · {{ preview.data.mesh.positive }} ·
            {{ preview.data.series?.map(series => series.map(s => Number((s[1]*1000).toFixed(6))).join(' / ')).join(' → ') }} mm</p>
          <p v-for="row in preview.data.daily" :key="row.day + row.pointId">{{ row.day }} · {{ row.pointId }} ·
            {{ row.valid ? Number(row.kWh.toFixed(6)) + ' kWh' : '—' }} · {{ t('缺测','Missing') }} {{ row.missing }}</p>
        </div>
        <div class="delivery-line">
          <span role="status">{{ progress && preview ? progress + ' / ' + preview.files.length : '' }}</span>
          <div><ElButton data-testid="delivery-check" :disabled="pending || keys.some(k => !inputs[k])" @click="validate">{{ t('预检','Validate') }}</ElButton>
          <ElButton data-testid="delivery-publish" type="primary" :disabled="pending || !preview" @click="publish">{{ t('发布工程配置','Publish setup') }}</ElButton></div>
        </div>
      </template>
    </div>
  </ElCard>
</template>
<style scoped>
.delivery-body { display:grid; gap:12px; min-width:0; }
.delivery-line,.delivery-nav { display:flex; align-items:center; justify-content:space-between; flex-wrap:wrap; gap:10px; }
.delivery-nav a { flex:1 1 135px; align-self:stretch; padding:10px; border:1px solid var(--el-border-color); border-radius:6px; color:var(--el-color-primary); text-decoration:none; }
.delivery-nav a:hover { background:var(--el-fill-color-light); }
.delivery-nav small { display:block; color:var(--el-text-color-regular); margin-block-start:6px; }
.delivery-file { border-bottom:1px solid var(--el-border-color-lighter); padding-block:8px; }
.delivery-file label { flex:1; min-width:150px; }
.delivery-file input { width:min(340px,100%); }
.delivery-body p { line-height:1.6; margin:0; overflow-wrap:anywhere; }
</style>
