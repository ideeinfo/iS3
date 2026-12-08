<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { PlatformError } from '../../api/platformClient'
import type { components, operations } from '../../generated/platform.openapi'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { useWorkbench } from '../../workbench/context'
import { useClientList } from '../../workbench/useClientList'
import type { ListedObject } from '../projects/projectCatalog'

type Dictionary = components['schemas']['MetaDictionary']
type GroupCreated = operations['createTwinGroup']['responses'][201]['content']['application/json']

const { api, auth, bearer, project, t } = useWorkbench()
const current = computed(() => project.setup?.twin)
type PublishedGroup = components['schemas']['PublishedTwinGroup']
type ModelJob = components['schemas']['ModelJobSummary']
const groups = ref<PublishedGroup[]>([])
const modelJobs = ref<ModelJob[]>([])
const queryGroupId = ref('')
const selectedGroup = computed(() => groups.value.find(item => item.groupId === queryGroupId.value))
const groupId = ref('')
const groupLabel = ref('')
const templateCode = ref('')
const objects = ref<ListedObject[]>([])
const objectsLoading = ref(false)
const objectsError = ref(false)
const result = ref<GroupCreated>()
const instances = ref<components['schemas']['TwinInstanceList']>()
const error = ref('')
const modalError = ref('')
const busy = ref(false)
const createOpen = ref(false)
const requestKey = ref<{ payload: string; key: string }>()

const byId = computed(() => new Map(objects.value.map(value => [String(value.objectId), value])))
const instanceList = useClientList(() => instances.value?.instances ?? [], {
  text: row => [row.objectId, byId.value.get(String(row.objectId))?.name ?? row.label, row.customModelId, ...row.subTypes],
  sortFields: {
    objectId: row => row.objectId,
    label: row => byId.value.get(String(row.objectId))?.name ?? row.label,
    customModelId: row => row.customModelId,
  },
})
const { query: instancesQuery, page: instancesPage, pageSize: instancesPageSize, total: instancesTotal, items: instanceRows } = instanceList

const filterKind = ref('')
const objectId = ref('')
const objectKinds = computed(() => [...new Set(objects.value.map(item => item.kind))].sort())
const groupObjects = computed(() => objects.value.filter(item => item.kind === filterKind.value))
const modelId = ref('')
const modelVersion = ref('')
const publishedModels = computed(() => modelJobs.value.filter(job => job.state === 'published'))
const modelIds = computed(() => [...new Set(publishedModels.value.map(item => item.modelId))])
const versions = computed(() => publishedModels.value.filter(item => item.modelId === modelId.value))
watch(versions, rows => {
  if (!rows.some(row => row.version === modelVersion.value)) modelVersion.value = rows[0]?.version ?? ''
})
const dictionary = ref('')
const dictionaryVersion = ref('1')
const dictionaries = ref<Dictionary[]>([])
const dictionariesLoading = ref(false)
const dictionaryError = ref(false)
const twinEnabled = computed(() => project.setupDocument?.capabilities?.twin !== false)
const canPublish = computed(() => auth.session?.role === 'project_admin' && twinEnabled.value)
const canReadObjects = computed(() => auth.session?.role === 'viewer' || auth.session?.allowedRoles.includes('viewer'))
const dictionaryCodes = computed(() => [...new Set(dictionaries.value.map(item => item.dictCode))])
const dictionaryVersions = computed(() => dictionaries.value.filter(item => item.dictCode === dictionary.value).map(item => item.version)
  .sort((left, right) => right.localeCompare(left, undefined, { numeric: true })))
const publishReady = computed(() => canPublish.value && !objectsLoading.value && !objectsError.value
  && !!groupId.value.trim() && !!groupLabel.value.trim() && !!templateCode.value.trim()
  && versions.value.some(row => row.version === modelVersion.value)
  && dictionaryVersions.value.includes(dictionaryVersion.value)
  && groupObjects.value.length > 0 && (!objectId.value || groupObjects.value.some(row => String(row.objectId) === objectId.value)))
const telemetry = ref('')
const simulation = ref('')
const linkedSubtables = computed(() => [...new Set(instances.value?.instances.flatMap(instance => instance.subTypes) ?? [])])

watch(filterKind, () => { objectId.value = '' })

watch(dictionaryVersions, versions => {
  if (!versions.includes(dictionaryVersion.value)) dictionaryVersion.value = versions[0] ?? ''
})

function openCreate() {
  if (!canPublish.value) return
  const defaults = current.value
  groupId.value = defaults?.group ?? ''
  groupLabel.value = defaults ? t(defaults.zh, defaults.en) : ''
  templateCode.value = defaults?.template ?? ''
  modelId.value = defaults?.model ?? ''
  dictionary.value = defaults?.dictionary ?? ''
  telemetry.value = defaults?.telemetry ?? ''
  simulation.value = defaults?.result ?? ''
  filterKind.value = defaults?.kind ?? ''
  objectId.value = ''
  modalError.value = ''
  createOpen.value = true
}

function kindName(kind: string) {
  const names: Record<string,[string,string]> = {
    area: ['片区', 'Area'], entrance: ['入口', 'Entrance'], facility: ['设施', 'Facility'], building: ['楼栋', 'Building'],
    component: ['构件', 'Component'], point: ['测点', 'Monitor'], monitor_point: ['测点', 'Monitor'],
  }
  const name = names[kind]
  return name ? t(...name) : kind
}

async function readDictionaries(signal?: AbortSignal) {
  const session = bearer.value
  dictionariesLoading.value = true
  dictionaryError.value = false
  try {
    const list = await api.json<Dictionary[]>('/dictionaries', { signal })
    if (session === bearer.value && !signal?.aborted) {
      if (!Array.isArray(list)) throw new Error('DICTIONARY_CATALOG')
      dictionaries.value = list
    }
  } catch {
    if (session === bearer.value && !signal?.aborted) dictionaryError.value = true
  } finally {
    if (session === bearer.value && !signal?.aborted) dictionariesLoading.value = false
  }
}

async function readObjects(signal?: AbortSignal) {
  if (!canReadObjects.value || objectsLoading.value) return
  const session = bearer.value
  const current = () => !signal?.aborted && session === bearer.value
  objectsError.value = false
  objectsLoading.value = true
  try {
    const catalog = await api.json<ListedObject[]>('/objects', { signal })
    if (current()) objects.value = catalog
  } catch {
    if (current()) objectsError.value = true
  } finally {
    if (current()) objectsLoading.value = false
  }
}

async function queryInstances(targetGroup: string, signal?: AbortSignal) {
  const requested = targetGroup.trim()
  if (!requested) return
  error.value = ''
  const session = bearer.value
  busy.value = true
  try {
    const loaded = await api.json<components['schemas']['TwinInstanceList']>('/twins/groups/{groupId}/instances',
      { params: { groupId: requested }, signal })
    if (session === bearer.value && requested === queryGroupId.value && !signal?.aborted) instances.value = loaded
  } catch (failure) {
    if (session !== bearer.value || signal?.aborted) return
    error.value = failure instanceof PlatformError ? `${failure.code} · ${failure.status}` : t('孪生目录暂不可用。', 'The twin catalog is unavailable.')
  } finally {
    if (session === bearer.value && !signal?.aborted) busy.value = false
  }
}

watch(bearer, async (session, _, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  objects.value = []
  objectsError.value = false
  objectsLoading.value = false
  result.value = undefined
  instances.value = undefined
  error.value = ''
  modalError.value = ''
  dictionaries.value = []
  dictionariesLoading.value = false
  dictionaryError.value = false
  queryGroupId.value = ''
  groups.value = []
  modelJobs.value = []
  createOpen.value = false
  requestKey.value = undefined
  busy.value = false
  if (!session) return
  if (canPublish.value) void readDictionaries(controller.signal)
  void readObjects(controller.signal)
  try {
    const [catalog, jobs] = await Promise.all([
      api.json<PublishedGroup[]>('/twins/groups', { signal: controller.signal }),
      canPublish.value ? api.json<ModelJob[]>('/models/jobs', { signal: controller.signal }) : Promise.resolve([]),
    ])
    if (controller.signal.aborted || session !== bearer.value) return
    groups.value = catalog
    modelJobs.value = jobs
    queryGroupId.value = catalog.find(item => item.groupId === current.value?.group)?.groupId ?? catalog[0]?.groupId ?? ''
    await queryInstances(queryGroupId.value, controller.signal)
  } catch (failure) {
    if (!controller.signal.aborted) error.value = failure instanceof PlatformError ? failure.code : t('目录读取失败。','Could not load the catalog.')
  }
}, { immediate: true })

async function submitTwinGroup() {
  const requestedGroup = groupId.value.trim()
  if (busy.value || !requestedGroup || !publishReady.value) return
  modalError.value = ''
  const session = bearer.value
  busy.value = true
  try {
    const subBindings: components['schemas']['TwinGroupRequest']['subBindings'] = []
    if (telemetry.value.trim()) subBindings.push({ subName: t('实时监测', 'Live monitoring'), subType: telemetry.value.trim(), category: 'telemetry' })
    if (simulation.value.trim()) subBindings.push({ subName: t('分析成果', 'Analysis result'), subType: simulation.value.trim(), category: 'simulation' })
    const body: components['schemas']['TwinGroupRequest'] = {
      groupId: requestedGroup, templateCode: templateCode.value.trim(), label: groupLabel.value.trim(),
      modelId: modelId.value, modelVersion: modelVersion.value, mainDictCode: dictionary.value, mainDictVersion: dictionaryVersion.value,
      filter: { kind: filterKind.value, ...(objectId.value ? { objectId: objectId.value } : {}) },
      subBindings,
    }
    const content = JSON.stringify(body)
    if (requestKey.value?.payload !== content) requestKey.value = { payload: content, key: crypto.randomUUID() }
    const created = await api.json<GroupCreated>('/twins/groups', {
      method: 'POST', body, idempotencyKey: requestKey.value.key,
    })
    if (session !== bearer.value) return
    result.value = created
    const catalog = await api.json<PublishedGroup[]>('/twins/groups')
    if (session !== bearer.value) return
    groups.value = catalog
    queryGroupId.value = requestedGroup
    const loaded = await api.json<components['schemas']['TwinInstanceList']>('/twins/groups/{groupId}/instances',
      { params: { groupId: requestedGroup } })
    if (session === bearer.value) {
      instances.value = loaded
      createOpen.value = false
      ElMessage.success(t(`孪生组 ${created.groupId} 发布成功，共 ${created.instanceCount} 个实例`, `Published ${created.groupId}`))
    }
  } catch (failure) {
    if (session === bearer.value) {
      if (failure instanceof PlatformError && failure.status === 409) {
        modalError.value = t('此分组编号已发布，请使用新的分组编号。', 'Use a new group ID. This group is already published.')
      } else {
        modalError.value = failure instanceof PlatformError ? `${failure.code} · ${failure.status}` : t('孪生组发布未完成。', 'Could not publish twin group.')
      }
    }
  } finally {
    if (session === bearer.value) busy.value = false
  }
}
</script>

<template>
  <article class="case-page" data-testid="p03-page">
    <Teleport defer to="#is3-page-actions">
      <ElButton type="primary" size="small" :disabled="!canPublish || project.setupLoading" data-testid="p03-open-create" @click="openCreate">
        {{ t('+ 新建孪生组', '+ New twin group') }}
      </ElButton>
    </Teleport>

    <ElAlert v-if="!twinEnabled" :title="t('当前工程未启用孪生组装。', 'Twin assembly is disabled by this project configuration.')"
      type="info" :closable="false" />
    <RoleActionGuard v-else
      :required-roles="['project_admin']"
      action-label-zh="组装与发布 L2 数字孪生组"
      action-label-en="assembling and publishing L2 twin groups"
    />

    <div class="twin-layout">
      <ElCard shadow="never" v-loading="busy">
        <template #header>
          <div class="is3-card-head">
            <div class="case-row" style="gap: 8px;">
              <h2>{{ t('已发布数字孪生体实例目录', 'Published digital twin instances') }}</h2>
              <ElTag v-if="result" type="success" size="small" data-testid="p03-state">
                {{ result.groupId }} · {{ t('已发布', 'Published') }} · {{ result.instanceCount }}
              </ElTag>
            </div>
          </div>
        </template>

        <div class="is3-toolbar">
          <div class="is3-toolbar-left">
            <ElSelect v-model="queryGroupId" filterable style="width: 210px" :disabled="!groups.length || busy"
              :aria-label="t('已发布孪生组', 'Published twin group')" :placeholder="t('选择已发布分组', 'Select published group')"
              data-testid="p03-query-group" @change="queryInstances(queryGroupId)">
              <ElOption v-for="item in groups" :key="item.groupId" :label="item.groupId" :value="item.groupId" />
            </ElSelect>
            <ElButton size="small" :disabled="busy || !queryGroupId" data-testid="p03-load" @click="queryInstances(queryGroupId)">
              {{ t('查询分组实例', 'Query group') }}
            </ElButton>
            <ElInput
              v-if="instances"
              v-model="instancesQuery"
              class="is3-list-search"
              clearable
              :placeholder="t('搜索实例编号、名称或构件', 'Search instances')"
              :aria-label="t('搜索孪生实例', 'Search twin instances')"
              data-testid="p03-instance-search"
            />
          </div>
        </div>

        <ElAlert v-if="error" :title="error" type="error" :closable="false" style="margin-bottom: 10px;" />

        <template v-if="instances && instances.instances.length">
          <ViewportTable
           :data="instanceRows"
            row-key="objectId"
            data-testid="p03-instances"
            fill
            :empty-text="t('没有匹配的孪生实例。', 'No matching twin instances.')"
            @sort-change="instanceList.sortBy">
            <ElTableColumn prop="objectId" sortable="custom" :label="t('实例编号', 'Object ID')" min-width="105">
              <template #default="{ row }"><code>{{ row.objectId }}</code></template>
            </ElTableColumn>
            <ElTableColumn prop="label" sortable="custom" :label="t('实例名称', 'Instance name')" min-width="145">
              <template #default="{ row }">{{ byId.get(String(row.objectId))?.name ?? row.label }}</template>
            </ElTableColumn>
            <ElTableColumn prop="customModelId" sortable="custom" :label="t('绑定构件标识', 'Component ID')" min-width="145">
              <template #default="{ row }"><code>{{ row.customModelId }}</code></template>
            </ElTableColumn>
            <ElTableColumn :label="t('关联子表', 'Linked subtables')" min-width="170">
              <template #default="{ row }">
                <div class="case-row" style="gap: 4px;">
                  <ElTag v-for="sub in row.subTypes" :key="sub" size="small" effect="light" type="primary">{{ sub }}</ElTag>
                </div>
              </template>
            </ElTableColumn>
          </ViewportTable>
          <ElPagination
            v-model:current-page="instancesPage"
            v-model:page-size="instancesPageSize"
            :total="instancesTotal"
            :page-sizes="[10, 20, 50]"
            :pager-count="5"
            layout="total, sizes, prev, pager, next"
            small
            class="is3-list-pagination"
            data-testid="p03-instance-pagination"
          />
        </template>
        <ElEmpty
          v-else
          :image-size="52"
          :description="t('当前项目尚无可见的已发布实例。', 'This project has no published instances in your scope.')"
        />
      </ElCard>

      <ElCard shadow="never">
        <template #header><h2 class="card-title">{{ t('孪生服务契约摘要', 'Twin service contract') }}</h2></template>
        <ElDescriptions :column="1" size="small" border>
          <ElDescriptionsItem :label="t('当前分组', 'Active group')"><code>{{ selectedGroup?.groupId ?? '—' }}</code></ElDescriptionsItem>
          <ElDescriptionsItem :label="t('模板编码', 'Template code')"><code>{{ instances?.templateCode ?? '—' }}</code></ElDescriptionsItem>
          <ElDescriptionsItem :label="t('已发布模型', 'Published model')"><code>{{ selectedGroup ? selectedGroup.modelId + ' · v' + selectedGroup.modelVersion : '—' }}</code></ElDescriptionsItem>
          <ElDescriptionsItem :label="t('关联子表与成果', 'Linked subtables and results')"><code>{{ linkedSubtables.join(' · ') || '—' }}</code></ElDescriptionsItem>
          <ElDescriptionsItem :label="t('当前实例数', 'Instances')">{{ instances?.instances.length ?? 0 }}</ElDescriptionsItem>
        </ElDescriptions>
      </ElCard>
    </div>

    <!-- 新建并发布 L2 数字孪生组弹窗 -->
    <ElDialog
      v-model="createOpen"
      :title="t('组装并发布 L2 数字孪生组', 'Assemble & Publish L2 Twin Group')"
      width="min(640px, 94vw)"
      append-to-body
      data-testid="p03-create-dialog"
    >
      <ElForm label-position="top" @submit.prevent="submitTwinGroup">
        <div class="twin-form-grid">
          <ElFormItem :label="t('分组编号', 'Group ID')" required>
            <ElInput v-model.trim="groupId" :disabled="busy" required data-testid="p03-group" />
          </ElFormItem>
          <ElFormItem :label="t('分组名称', 'Group name')" required>
            <ElInput v-model.trim="groupLabel" :disabled="busy" required data-testid="p03-label" />
          </ElFormItem>
          <ElFormItem :label="t('模板编码', 'Template code')" required>
            <ElInput v-model.trim="templateCode" :disabled="busy" required data-testid="p03-template" />
          </ElFormItem>
          <ElFormItem :label="t('已发布模型', 'Published model')" required>
            <ElSelect v-model="modelId" filterable :disabled="busy || !canPublish" data-testid="p03-model">
              <ElOption v-for="id in modelIds" :key="id" :value="id" :label="id" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('模型版本', 'Model version')" required>
            <ElSelect v-model="modelVersion" :disabled="busy || !versions.length" data-testid="p03-model-version">
              <ElOption v-for="row in versions" :key="row.version" :value="row.version" :label="'v' + row.version" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('主表字典', 'Main dictionary')" required>
            <ElSelect v-model="dictionary" filterable :disabled="busy || !canPublish" :loading="dictionariesLoading"
              :placeholder="t('选择主表字典', 'Select a dictionary')" data-testid="p03-dictionary">
              <ElOption v-for="code in dictionaryCodes" :key="code" :value="code" :label="code" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('主表版本', 'Dictionary version')" required>
            <ElSelect v-model="dictionaryVersion" :disabled="busy || !canPublish || !dictionaryVersions.length"
              :placeholder="t('选择已发布版本', 'Select a published version')" data-testid="p03-dictionary-version">
              <ElOption v-for="ver in dictionaryVersions" :key="ver" :value="ver" :label="`v${ver}`" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('对象类别', 'Object category')" required>
            <ElSelect v-model="filterKind" filterable :loading="objectsLoading" :disabled="busy || !objectKinds.length"
              :placeholder="t('选择已登记的类别', 'Select a registered category')" data-testid="p03-kind">
              <ElOption v-for="kind in objectKinds" :key="kind" :value="kind" :label="kindName(kind)" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('工程对象', 'Engineering object')">
            <ElSelect v-model="objectId" clearable filterable :disabled="busy || !groupObjects.length" data-testid="p03-object"
              :placeholder="t('此类别全部对象', 'All objects in this category')">
              <ElOption v-for="item in groupObjects" :key="String(item.objectId)" :value="String(item.objectId)"
                :label="`${item.objectId} · ${item.name}`" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('感知子表', 'Telemetry subtable')">
            <ElInput v-model.trim="telemetry" :disabled="busy" data-testid="p03-telemetry" />
          </ElFormItem>
          <ElFormItem :label="t('分析成果', 'Simulation result')">
            <ElInput v-model.trim="simulation" :disabled="busy" data-testid="p03-result" />
          </ElFormItem>
        </div>

        <ElAlert v-if="dictionaryError" type="warning" :closable="false" style="margin-bottom: 10px;">
          <template #title>{{ t('字典目录未能读取。', 'Could not load the dictionary catalog.') }}</template>
          <ElButton link :disabled="dictionariesLoading" @click="readDictionaries()">{{ t('重试', 'Retry') }}</ElButton>
        </ElAlert>
        <ElAlert v-else-if="canPublish && !dictionariesLoading && !dictionaryCodes.length" type="info" :closable="false" style="margin-bottom: 10px;"
          :title="t('请先在「元数据字典」中为主表字典发布版本。', 'Publish a version of the main dictionary first.')" />
        <ElAlert v-if="!modelIds.length && !busy" type="info" :closable="false"
          :title="t('请先发布工程模型。', 'Publish a project model first.')" />
        <ElAlert v-if="objectsError" type="warning" :closable="false" :title="t('工程台账未能读取。', 'Could not load the project registry.')">
          <ElButton link @click="readObjects()">{{ t('重试', 'Retry') }}</ElButton>
        </ElAlert>
        <ElAlert v-else-if="!canReadObjects" type="info" :closable="false"
          :title="t('选择工程对象需要台账查阅权限。', 'Object selection requires registry access.')" />
        <ElAlert v-else-if="!objectsLoading && !objectKinds.length" type="info" :closable="false"
          :title="t('请先登记工程对象。', 'Register engineering objects first.')" />
        <ElAlert v-if="modalError" :title="modalError" type="error" show-icon :closable="false" />
      </ElForm>
      <template #footer>
        <ElButton @click="createOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :loading="busy" :disabled="!publishReady" data-testid="p03-create" @click="submitTwinGroup">
          {{ t('发布孪生组', 'Publish twin group') }}
        </ElButton>
      </template>
    </ElDialog>
  </article>
</template>

<style scoped>
.card-title { margin: 0; font-size: 14px; font-weight: 600; }
.twin-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.75fr) minmax(270px, 1fr);
  gap: 14px;
  align-items: stretch;
}
.twin-form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px 14px; }
.twin-layout :deep(.el-descriptions__content) { overflow-wrap:anywhere; }
.twin-form-grid :deep(.el-form-item) { min-width:0; }
@media (max-width: 960px) { .twin-layout { grid-template-columns: 1fr; } }
@media (max-width: 640px) { .twin-form-grid { grid-template-columns: 1fr; } }
</style>
