<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { metre } from '../scenes/floodScene'
import type { SurveyedFacility } from '../scenes/sceneProfiles'
import { useFacilityReplay } from '../scenes/useFacilityReplay'
import { useIotDirectoryCommands } from './iotDirectory'

type State = components['schemas']['FacilityZoneBindingState']
type Selection = { pointId: string; channelId: string }
const props = defineProps<{ facility: SurveyedFacility }>()
const { api, project, sessionKey, t } = useWorkbench()
const { execute } = useIotDirectoryCommands()
const state = ref<State>()
const selections = ref<Record<string, Selection>>({})
const loading = ref(false)
const saving = ref(false)
const saved = ref(false)
const problem = ref<'read' | 'denied' | 'conflict' | 'save'>()
const { dataset, status, frame, index, select, load: loadReplay } = useFacilityReplay(api,
  () => project.currentProjectId, () => props.facility, ref(true), ref(false))
const scope = computed(() => JSON.stringify([sessionKey.value, props.facility.id, props.facility.model, props.facility.replay]))
const points = computed(() => Array.from(new Set(state.value?.choices.map(row => row.pointId))))
const rows = computed(() => (dataset.value?.zones ?? []).map(zone => {
  const link = state.value?.links.find(item => item.zoneId === zone.id)
  const selection = selections.value[zone.id]
  return { ...zone, link, selection, pointId: selection?.pointId ?? link?.channel?.pointId ?? '',
    channelId: selection?.channelId ?? link?.channel?.channelId ?? '',
    zoneObjectId: link?.zoneObjectId,
    zoneName: link?.zoneName,
    boundarySource: link?.boundarySource,
    depth: frame.value?.zones.find(item => item.zoneId === zone.id)?.depthM }
}))
function boundaryBadge(source?: string) {
  switch (source) {
    case 'simulation': return t('模拟划分', 'Simulation')
    case 'survey': return t('测绘边界', 'Survey')
    case 'model_feature': return t('模型要素', 'Model feature')
    case 'manual': return t('人工绘制', 'Manual')
    default: return ''
  }
}
const ready = computed(() => !!state.value?.canWrite && status.value === 'ready' && !!rows.value.length && !loading.value
  && !saving.value && problem.value !== 'conflict' && problem.value !== 'denied'
  && rows.value.every(row => (!row.link || row.link.channel || row.selection) && (!row.pointId || row.channelId))
  && (state.value.revision === 0 || Object.keys(selections.value).length > 0))
const spansDates = computed(() => new Set(dataset.value?.frames.map(item => item.time.slice(0, 10))).size > 1)

let pending: AbortController | undefined
async function read() {
  pending?.abort()
  const request = new AbortController()
  pending = request
  state.value = undefined
  saved.value = false
  selections.value = {}
  problem.value = undefined
  loading.value = true
  try {
    const current = await api.json<State>('/iot/facility-zone-bindings', { signal: request.signal })
    if (!request.signal.aborted) state.value = current
  } catch (error) {
    if (!request.signal.aborted) problem.value = error instanceof PlatformError && error.status === 403 ? 'denied' : 'read'
  } finally {
    if (!request.signal.aborted) loading.value = false
  }
}
watch(scope, () => { saving.value = false; void read() }, { immediate: true, flush: 'sync' })
onBeforeUnmount(() => pending?.abort())

function update(zoneId: string, selection: Selection) {
  saved.value = false
  if (problem.value === 'save') problem.value = undefined
  selections.value[zoneId] = selection
}
async function save() {
  const initial = state.value
  if (!initial || !ready.value) return
  const started = scope.value
  saving.value = true
  problem.value = undefined
  try {
    const result = await execute<State>('/iot/facility-zone-bindings', 'PUT', {
      facilityId: initial.facilityId, source: initial.source, expectedRevision: initial.revision,
      links: rows.value.flatMap(row => row.channelId ? [{
        zoneId: row.id, pointId: row.pointId, channelId: row.channelId,
        ...(row.zoneObjectId ? { zoneObjectId: row.zoneObjectId } : {}),
      }] : []),
    })
    if (started !== scope.value) return
    state.value = result
    selections.value = {}
    saved.value = true
  } catch (error) {
    if (started === scope.value) problem.value = error instanceof PlatformError && error.code === 'FACILITY_BINDING_CONFLICT' ? 'conflict'
      : error instanceof PlatformError && error.status === 403 ? 'denied' : 'save'
  } finally {
    if (started === scope.value) saving.value = false
  }
}
</script>

<template>
  <section class="is3-panel facility-bindings" data-testid="p09-facility-bindings" :data-revision="state?.revision" :aria-busy="loading || saving">
    <header class="is3-card-head facility-heading">
      <h2>{{ t(facility.buttonZh, facility.buttonEn) }}</h2>
      <div class="case-row">
        <ElButton size="small" :disabled="loading || saving" @click="read(); loadReplay()">{{ t('刷新', 'Refresh') }}</ElButton>
        <ElButton v-if="state?.canWrite" type="primary" size="small" :loading="saving" :disabled="!ready"
          data-testid="p09-facility-save" @click="save">{{ t('保存关联', 'Save bindings') }}</ElButton>
      </div>
    </header>
    <dl class="facility-source">
      <dt>{{ t('设施模型', 'Facility model') }}</dt>
      <dd><code>{{ facility.model.assetId }} @ {{ facility.model.version }}</code>
        <ElTag size="small" type="success" effect="plain">{{ t('沿父子关系继承', 'Inherited via hierarchy') }}</ElTag></dd>
      <dt>{{ t('模拟来源', 'Simulation source') }}</dt>
      <dd v-if="facility.replay"><code>{{ facility.replay.assetId }} @ {{ facility.replay.version }}</code>
        <ElTag size="small" type="info">{{ t('情景模拟', 'Scenario simulation') }}</ElTag></dd>
    </dl>
    <ElAlert v-if="state && !state.canWrite" type="info" :closable="false"
      :title="t('当前岗位可查看关联。保存需要有工程权限的物联接入工程师。', 'This role can view bindings. Saving requires project access and the IoT Engineer role.')" />
    <p v-if="loading || status === 'loading'" class="case-caption" role="status">{{ t('正在读取分区关联和模拟数据…', 'Loading zone bindings and simulation data…') }}</p>
    <ElAlert v-else-if="problem === 'denied' || status === 'denied'" type="warning" :closable="false"
      :title="t('当前岗位或对象范围无法读取或保存设施关联。', 'Your role or object scope cannot read or save these facility bindings.')" />
    <ElAlert v-else-if="problem === 'read' || status === 'missing' || status === 'failed'" type="error" :closable="false"
      :title="t('模拟数据或分区关联暂不可用，请核对已登记的资产后刷新。', 'Simulation data or zone bindings are unavailable. Check the registered asset and refresh.')" />
    <template v-else-if="state && dataset">
      <label class="facility-time">{{ t('模拟时次', 'Simulation time') }}
        <select :value="index" data-testid="p09-simulation-time" @change="select(Number(($event.target as HTMLSelectElement).value))">
          <option v-for="(item, i) in dataset.frames" :key="item.time" :value="i">
            {{ spansDates ? item.time.slice(0, 16).replace('T', ' ') : item.time.slice(11, 16) }}
          </option>
        </select>
      </label>
      <p v-if="state.canWrite && !points.length" class="case-caption">
        {{ t('暂无匹配的已启用通道。', 'No matching enabled channels are available.') }}
        <RouterLink to="/iot/channels">{{ t('设备与通道', 'Devices and channels') }}</RouterLink>
      </p>
      <div class="facility-table">
        <table>
          <thead><tr>
            <th scope="col">{{ t('分区', 'Zone') }}</th>
            <th scope="col">{{ t('台账测点', 'Registered point') }}</th>
            <th scope="col">{{ t('设备通道', 'Device channel') }}</th>
            <th scope="col">{{ t('模拟水深', 'Simulated depth') }}</th>
            <th scope="col">{{ t('状态', 'Status') }}</th>
          </tr></thead>
          <tbody>
            <tr v-for="row in rows" :key="row.id" :data-zone="row.id" :data-zone-object="row.zoneObjectId">
              <th scope="row">
                <template v-if="row.zoneObjectId">
                  <code>{{ row.zoneObjectId }}</code><br>
                  <small>{{ row.zoneName || t(row.zh, row.en) }} · {{ row.id }}<template v-if="boundaryBadge(row.boundarySource)"> · {{ boundaryBadge(row.boundarySource) }}</template></small>
                </template>
                <template v-else>{{ t(row.zh, row.en) }} <small>{{ row.id }}</small></template>
              </th>
              <td v-if="state.canWrite">
                <select :value="row.pointId" :aria-label="t(row.zh + '测点', row.en + ' point')" :disabled="saving"
                  @change="update(row.id, { pointId: ($event.target as HTMLSelectElement).value, channelId: '' })">
                  <option value="">{{ t('未关联', 'Unlinked') }}</option>
                  <option v-for="point in points" :key="point" :value="point"
                    :disabled="rows.some(other => other.id !== row.id && other.pointId === point)">{{ point }}</option>
                </select>
              </td>
              <td v-else><code>{{ row.pointId || '—' }}</code></td>
              <td v-if="state.canWrite">
                <select :value="row.channelId" :aria-label="t(row.zh + '设备通道', row.en + ' device channel')" :disabled="!row.pointId || saving"
                  @change="update(row.id, { pointId: row.pointId, channelId: ($event.target as HTMLSelectElement).value })">
                  <option value="">{{ t('选择已启用通道', 'Select an enabled channel') }}</option>
                  <option v-for="channel in state.choices.filter(ch => ch.pointId === row.pointId)" :key="channel.channelId" :value="channel.channelId">
                    {{ channel.deviceId }} / {{ channel.wireChannel }}
                  </option>
                </select>
              </td>
              <td v-else><code>{{ row.link?.channel ? row.link.channel.deviceId + ' / ' + row.link.channel.wireChannel : '—' }}</code></td>
              <td class="facility-depth">{{ metre(row.depth) }}</td>
              <td>
                <ElTag v-if="row.selection" size="small" type="info">{{ t('待保存', 'Unsaved') }}</ElTag>
                <ElTag v-else-if="row.link?.channel" size="small" type="success">{{ t('已关联', 'Linked') }}</ElTag>
                <template v-else-if="row.link">
                  <ElTag size="small" type="warning">{{ t('关联不可用', 'Link unavailable') }}</ElTag>
                  <ElButton v-if="state.canWrite" size="small" link :disabled="saving" @click="update(row.id, {pointId:'',channelId:''})">
                    {{ t('解除关联', 'Remove link') }}
                  </ElButton>
                </template>
                <ElTag v-else size="small" type="info">{{ t('未关联', 'Unlinked') }}</ElTag>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <ElAlert v-if="problem === 'conflict'" type="warning" :closable="false"
        :title="t('设施来源或分区关联已更新，请刷新后再保存。', 'The facility source or zone bindings changed. Refresh before saving again.')" />
      <ElAlert v-else-if="problem === 'save'" type="error" :closable="false"
        :title="t('保存失败，请核对测点和通道是否仍然匹配。', 'Could not save. Check that the points and channels still match.')" />
      <ElAlert v-else-if="saved" type="success" :closable="false" data-testid="p09-facility-saved"
        :title="t('分区关联已保存。', 'Facility zone bindings saved.')" />
    </template>
  </section>
</template>

<style scoped>
.facility-bindings { display: grid; align-content: start; gap: 14px; padding: 16px; overflow: auto; }
.facility-heading, .facility-heading .case-row { flex-wrap: wrap; gap: 8px; }
.facility-heading .el-button { margin: 0; }
.facility-source { display: grid; grid-template-columns: max-content minmax(0, 1fr); gap: 7px 12px; margin: 0; }
.facility-source dt, small { color: var(--muted); }
.facility-source dd { margin: 0; display: flex; align-items: center; flex-wrap: wrap; gap: 8px; overflow-wrap: anywhere; }
.facility-time { display: flex; align-items: center; gap: 8px; }
select { max-width: 100%; min-height: 32px; padding: 4px 8px; font: inherit; color: var(--text);
  border-radius: 5px; border: 1px solid var(--line); background: var(--panel); }
select:focus-visible { outline: 2px solid var(--accent); outline-offset: 2px; }
select:disabled { color: var(--muted); }
.facility-table { overflow: auto; }
table { width: 100%; border-collapse: collapse; white-space: nowrap; }
thead { background: var(--panel-raised); }
th, td { padding: 9px; border-block-end: 1px solid var(--line); text-align: start; }
.facility-depth { font-variant-numeric: tabular-nums; }
</style>
