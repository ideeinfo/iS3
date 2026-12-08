<script setup lang="ts">
import { measurementText } from './measurementFormat'
import { computed, nextTick, ref, watch } from 'vue'
import PointDirectory from './PointDirectory.vue'
import { useMeasurementPage } from './measurementPage'
import BindingRevisionHistory from './BindingRevisionHistory.vue'
import FacilityZoneBindingForm from './FacilityZoneBindingForm.vue'
import FloatingGlassWing from '../../components/FloatingGlassWing.vue'
import RoleActionGuard from '../../components/RoleActionGuard.vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { ListedObject } from '../projects/projectCatalog'
import { fromModelPosition, modelPosition, type ModelPart } from './pointCatalog'
import GeographicProjectView from '../scenes/GeographicProjectView.vue'
import OfficialFbxViewport from '../scenes/OfficialFbxViewport.vue'
import { projectSceneProfile } from '../scenes/sceneProfiles'
import type { WaterGaugePreview } from './northEntranceFrames'

type Binding = components['schemas']['UnifyIotTwinBindingRequest']
type Result = components['schemas']['UnifyIotTwinBindingResult']
type Workspace = components['schemas']['IotTwinWorkspace']
type Observation = components['schemas']['Observation']
type Coordinate = Binding['markerCoord']
type Anchor = [number, number, number]

const { api, auth, bearer, project, t } = useWorkbench()
const sceneProfile = computed(() => projectSceneProfile(project))
const facility = computed(() => sceneProfile.value.surveyedFacility)
const hasFacilityReplay = computed(() => !!facility.value?.replay)
const view = ref<'facility' | 'model'>('model')
watch([() => project.currentProjectId, hasFacilityReplay], ([, hasReplay]) => {
  view.value = hasReplay ? 'facility' : 'model'
}, { immediate: true })
const configured = computed(() => project.setup?.iot)
const profile = computed(() => {
  const setup = configured.value
  if (setup) return { assetId: setup.modelAsset.assetId, productId: setup.productId, channel: setup.channel,
    sampledAt: setup.sampledAt, objects: Object.values(setup.points).map(point => point.objectId), rules: setup.rules }
  return { assetId: '', productId: '', channel: '', sampledAt: '', objects: [] as string[], rules: [] as Binding['conditionRules'] }
})
const precision = computed(() => configured.value?.signal?.decimals ?? sceneProfile.value.resultBinding?.decimals ?? 0)
const isWater = computed(() => !!project.setup?.flood)
const canPreview = computed(() => auth.session?.role === 'iot_engineer')
const canWrite = computed(() => auth.session?.role === 'iot_engineer')
const leftCollapsed = ref(window.matchMedia('(max-width: 560px)').matches)
const rightCollapsed = ref(window.matchMedia('(max-width: 720px)').matches)
const workspace = ref<Workspace>()
const pageDirectory = useMeasurementPage()
const directoryControls = pageDirectory.controls
const catalogPoints = computed(() => pageDirectory.data.value.items.map(p => ({ ...p, parentId:p.parentId ?? null, kind:"point" })))
const selectedRecord = ref<ListedObject>()
const staleBinding = ref(false)
const anchors = ref<Record<string, Anchor>>({})
const pointId = ref('')
const viewport = ref<InstanceType<typeof OfficialFbxViewport>>()
const mode = ref<'model'|'gis'>('model')
const placing = ref(false)
const parts = ref<ModelPart[]>([])
const partKey = ref('')
const partSearch = ref('')
const matchingParts = computed(() => {
  const query = partSearch.value.trim().toLocaleLowerCase()
  return parts.value.filter(part => [part.key, part.label, part.assetId].some(text => text.toLocaleLowerCase().includes(query)))
})
const picked = ref<Coordinate>()
const gateway = ref('')
const productKey = ref('')
const chosenPointBinding = computed(() => workspace.value?.bindings.find(row => row.siteMode === project.site && row.pointId === pointId.value))
const modelPart = computed(() => parts.value.find(item => item.key === partKey.value))
const inputMode = computed(() => [{label:t('模型','Model'),value:'model'},{label:t('GIS 地图','GIS map'),value:'gis'}])
const readyParts = (items: ModelPart[]) => { parts.value=items }
const productValue = (item: { productId:string; version:string }) => JSON.stringify([item.productId,item.version])
const device = ref('')
const channel = ref(profile.value.channel)
const raw = ref<number>()
const marker = ref<Result>()
const sample = ref<Observation>()
const issue = ref('')
const catalogIssue = ref('')
const busy = ref(false)
const catalogLoading = ref(false)
const generation = ref(0)

function objectFor(point: ListedObject) {
  return configured.value?.points[String(point.objectId)]?.objectId ?? String(point.parentId ?? '')
}
const pointOptions = computed(() => pageDirectory.known.value.map(p=>({...p, parentId:p.parentId ?? null,kind:"point"})))
const directory = computed(() => {
  const bindings = workspace.value?.bindings.filter(row => row.siteMode === project.site) ?? []
  const bound = new Set(bindings.map(row => row.pointId))
  return catalogPoints.value.map(row => {
    const entry={id:row.objectId,name:row.name,category:row.category,context:[row.parentName,row.channel].filter(Boolean).join(" · "),locatable:!!configured.value?.points[row.objectId]?.anchor || bound.has(row.objectId)}
    const element = configured.value?.points[entry.id]?.objectId ?? ''
    const located = entry.locatable || !!anchors.value[element]
    return { ...entry, locatable: located, badge: bound.has(entry.id) ? t('已关联', 'Bound')
      : located ? t('可定位', 'Located') : t('未布点', 'Unplaced') }
  })
})
const pickLabels = computed(() => [...new Set(Object.values(configured.value?.points ?? {}).map(item => item.objectId))])
const point = computed(() => pointOptions.value.find(item => String(item.objectId) === pointId.value) ?? selectedRecord.value)
const currentBinding = computed(() => configured.value?.points[pointId.value])
const selected = computed(() => partKey.value)
const componentId = computed(() => {
  if (!partKey.value) return ''
  return currentBinding.value?.objectId === partKey.value ? currentBinding.value.componentId : partKey.value
})
const product = computed(() => workspace.value?.products.find(item => productValue(item) === productKey.value))
const template = computed(() => product.value?.template)
const channelBinding = computed(() => workspace.value?.bindings.find(item => item.siteMode === project.site
  && item.deviceId === device.value && item.channelCode === channel.value))
const saved = computed(() => channelBinding.value?.pointId === pointId.value
  && channelBinding.value.bimElementId === componentId.value ? channelBinding.value : undefined)

const coordinate = computed<Coordinate | undefined>(() => {
  if (picked.value) return picked.value
  const previous = chosenPointBinding.value
  if (previous?.bimElementId === componentId.value && previous.markerCoord) return previous.markerCoord
  if (currentBinding.value?.objectId === partKey.value && currentBinding.value.anchor) return currentBinding.value.anchor
  const part=modelPart.value, anchor=anchors.value[partKey.value]
  if (currentBinding.value?.objectId !== partKey.value || !part || !anchor) return
  return { ...fromModelPosition(anchor,part), placement:{method:'configured-anchor',asset:{assetId:part.assetId,version:part.version},
    layerId:part.layerId,unit:'m',verticalDatum:'model-local',configurationVersion:project.setupState?.currentVersion} }
})
const inModel = computed(() => coordinate.value && modelPart.value
  ? modelPosition(coordinate.value,modelPart.value, isWater.value ? project.activeProject?.spatial.localCrs : undefined) : undefined)
const selectedRules = computed(() => {
  const metric = configured.value?.channels?.find(item => item.channel === channel.value
    && item.productId === product.value?.productId && item.productVersion === product.value?.version)
  if (metric) return metric.rules
  return channel.value === profile.value.channel && product.value?.productId === profile.value.productId ? profile.value.rules : []
})
const rule = computed(() => {
  const value = sample.value?.value
  if (value == null) return undefined
  return selectedRules.value.find(item => {
    if (item.operator === '>=') return value >= item.threshold
    if (item.operator === '>') return value > item.threshold
    if (item.operator === '<=') return value <= item.threshold
    return value < item.threshold
  })
})
const colors = computed(() => selected.value ? { [selected.value]: rule.value?.color ?? '#459aee' } : {})
const markerLabel = computed(() => sample.value?.value == null ? componentId.value
  : componentId.value + ' · ' + measurementText(sample.value.value, precision.value) + ' ' + sample.value.unit)
const telemetryReady = computed(() => !!(pointId.value && gateway.value.trim().length >= 2
  && device.value.trim().length >= 2 && channel.value.trim() && product.value && !catalogLoading.value && !busy.value))
const placementReady = computed(() => {
  const placement = coordinate.value?.placement
  if (!placement) return project.setup?.schemaVersion === 1 && !!coordinate.value
  return !!placement.configurationVersion && placement.configurationVersion === project.setupState?.currentVersion
})
const bindingReady = computed(() => !staleBinding.value && telemetryReady.value && !!componentId.value && placementReady.value)
const placementMessage = computed(() => canWrite.value && !!pointId.value && !!componentId.value && !placing.value && !placementReady.value
  ? t('请在当前模型或 GIS 上布点后提交。', 'Place the point on the current model or GIS before submitting.') : '')
function explain(error: unknown) {
  return error instanceof PlatformError ? error.code + ' · ' + error.status
    : t('设备与构件操作未完成。', 'The device and component operation did not complete.')
}

function usePoint(id: string) {
  staleBinding.value=false
  selectedRecord.value=pointOptions.value.find(item=>item.objectId===id)
  pointId.value = id || ''
  picked.value=undefined; placing.value=false
  const existing=chosenPointBinding.value, seed=currentBinding.value
  partKey.value=existing && existing.bimElementId!==seed?.componentId ? existing.bimElementId : seed?.objectId ?? ''
  gateway.value=existing?.gatewayId ?? configured.value?.gatewayId ?? workspace.value?.bindings.find(row => row.siteMode===project.site)?.gatewayId ?? ''
  channel.value=existing?.channelCode ?? seed?.channel ?? profile.value.channel
  device.value=existing?.deviceId ?? seed?.deviceId ?? ''
  const offered=workspace.value?.products
  const channelSetup=configured.value?.channels?.find(item=>item.channel===channel.value)
  const preferredId=existing?.productId ?? channelSetup?.productId ?? profile.value.productId
  const preferredVersion=existing?.productVersion ?? channelSetup?.productVersion
  const entry=offered?.find(p=>p.productId===preferredId && (!preferredVersion || p.version===preferredVersion))
  productKey.value=entry ? productValue(entry) : ''
  raw.value=seed?.raw
  const placement = existing?.markerCoord.placement?.method
  if (placement === 'gis-surface') {
    mode.value = 'gis'
  } else {
    if (placement === 'model-surface' || placement === 'configured-anchor') mode.value = 'model'
    if (selected.value) void nextTick(() => viewport.value?.focusObject(selected.value,inModel.value))
  }
}
function choosePart(id:string) {
  partKey.value=id; picked.value=undefined; placing.value=false
  if (id) viewport.value?.focusObject(id)
}
function pickModel(id: string) {
  if (busy.value) return
  const match = pointOptions.value.find(item => objectFor(item)===id)
  if (match && !placing.value && !pointId.value) usePoint(String(match.objectId))
  else choosePart(id)
}
function placeModel(id:string, hit:Anchor) {
  const part=parts.value.find(item=>item.key===id)
  if (!part || !placing.value || !canWrite.value || !pointId.value) return
  partKey.value=id
  picked.value={...fromModelPosition(hit,part),placement:{method:'model-surface',asset:{assetId:part.assetId,version:part.version},
    modelReference:{assetId:part.assetId,version:part.version},layerId:part.layerId,verticalDatum:'model-local',unit:'m',configurationVersion:project.setupState?.currentVersion}}
  placing.value=false
  viewport.value?.focusObject(id,hit)
}
function placeGis(hit:Coordinate) {
  if (!placing.value || !canWrite.value || !pointId.value || !modelPart.value || !hit.placement) return
  const part=modelPart.value
  picked.value={...hit,placement:{...hit.placement,modelReference:{assetId:part.assetId,version:part.version}}}
  placing.value=false
}
function miss() { issue.value=t('该位置没有可用的表面或高程，请重新点选。','No surface or elevation at this location. Pick again.') }
watch(mode, () => { placing.value=false })
watch([pointId, device, gateway, channel, raw], () => {
  sample.value = undefined
  marker.value = undefined
  issue.value = ''
})

watch([bearer, generation, configured, () => project.setupLoading, view], async ([session], _, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  workspace.value = undefined
  selectedRecord.value=undefined
  staleBinding.value=false
  partSearch.value = ''
  partKey.value=''; picked.value=undefined; placing.value=false
  pointId.value = ''
  device.value = ''
  raw.value = undefined
  catalogIssue.value = ''
  if (!session || project.setupLoading || view.value === 'facility') {
    catalogLoading.value = false
    return
  }
  catalogLoading.value = true
  try {
    const entry = await api.json<Workspace>('/iot/twin-bindings', { signal: controller.signal })
    if (controller.signal.aborted) return
    workspace.value=entry
    const active = entry.bindings.find(item => item.siteMode === project.site)
    usePoint(active?.pointId ?? '')
  } catch (error) {
    if (!controller.signal.aborted) catalogIssue.value = explain(error)
  } finally {
    if (!controller.signal.aborted) catalogLoading.value = false
  }
}, { immediate: true })

async function reloadBinding() {
  const session=bearer.value, id=pointId.value
  busy.value=true
  try {
    const current=await api.json<Workspace>('/iot/twin-bindings')
    if (session!==bearer.value) return
    workspace.value=current
    usePoint(id)
    issue.value=''
  } catch(error) { if (session===bearer.value) issue.value=explain(error) }
  finally { if (session===bearer.value) busy.value=false }
}
async function submit(kind: 'preview' | 'unify') {
  const chosen = product.value
  const markerCoord = coordinate.value
  const value = raw.value
  if (!telemetryReady.value || !chosen) return
  if (kind === 'preview' ? !canPreview.value || value == null : !canWrite.value || !bindingReady.value) return
  const session = bearer.value
  const bindingId = channelBinding.value?.bindingId ?? ['UNI', pointId.value, device.value, channel.value].join('-')
  const form = { gatewayId: gateway.value, deviceId: device.value, channelCode: channel.value, pointId: pointId.value }
  issue.value = ''
  busy.value = true
  try {
    if (kind === 'preview') {
      const response = await api.json<WaterGaugePreview>('/iot/previews', { method: 'POST', body: {
        product: { productId: chosen.productId, version: chosen.version },
        bindings: [{ deviceId: form.deviceId, channel: form.channelCode, pointId: form.pointId }],
        messages: [{ deviceId: form.deviceId, channel: form.channelCode, seq: 1,
          sampledAt: profile.value.sampledAt || new Date().toISOString(), payload: { [chosen.template.field]: value } }],
      } })
      if (session === bearer.value) sample.value = response.samples[0]
    } else if (markerCoord) {
      const body: Binding = {
        ...form, bindingId, expectedRevision: channelBinding.value?.revision ?? 0, siteMode: project.site, productId: chosen.productId, productVersion: chosen.version,
        unitFactor: chosen.template.factor, engineMode: 'builtin', bimElementId: componentId.value, markerCoord,
        conditionRules: selectedRules.value,
      }
      const response = await api.json<Result>('/iot/twin-bindings:unify', { method: 'POST', body })
      if (session === bearer.value && workspace.value) {
        const entry = {
          ...form, bindingId: response.bindingId, siteMode: body.siteMode, productId: body.productId,
          productVersion: body.productVersion, bimElementId: body.bimElementId, markerCoord, status: 'active' as const,
        }
        const verified = await api.json<Workspace>('/iot/twin-bindings')
        if (session !== bearer.value) return
        const stored=verified.bindings.find(row=>row.bindingId===entry.bindingId && row.pointId===form.pointId)
        if (!stored) throw new Error('Binding missing after write')
        workspace.value=verified
        picked.value=stored.markerCoord
        marker.value = response
      }
    }
  } catch (error) {
    if (session === bearer.value) {
      staleBinding.value = error instanceof PlatformError && error.code === 'BINDING_REVISION_CONFLICT'
      issue.value = staleBinding.value ? t('绑定已更新。重新载入后核对构件和坐标。','Binding changed. Reload and review the component and location.') : explain(error)
    }
  } finally { busy.value = false }
}
</script>

<template>
  <article class="case-page binding-page" data-testid="p09-page">
    <div v-if="hasFacilityReplay" class="case-row binding-views" role="group" :aria-label="t('绑定方式', 'Binding mode')">
      <ElButton size="small" :type="view === 'facility' ? 'primary' : 'default'" :aria-pressed="view === 'facility'"
        @click="view = 'facility'">{{ t('设施分区', 'Facility zones') }}</ElButton>
      <ElButton size="small" :type="view === 'model' ? 'primary' : 'default'" :aria-pressed="view === 'model'"
        @click="view = 'model'">{{ t('构件布点', 'Component placement') }}</ElButton>
    </div>
    <FacilityZoneBindingForm v-if="view === 'facility' && facility" :key="project.currentProjectId" :facility="facility" />
    <template v-else>
    <RoleActionGuard
      :required-roles="['iot_engineer']"
      action-label-zh="物联测点与三维构件四元一体化挂接"
      action-label-en="unified IoT-to-3D twin binding"
    />
    <section class="binding-layout">
      <div class="binding-toolbar">
        <div class="case-row"><strong>{{ t('空间视图', 'Spatial view') }}</strong>
          <ElSegmented v-model="mode" :options="inputMode" size="small" data-testid="p09-mode" />
          <ElButton size="small" :disabled="!pointId || !modelPart || !canWrite || busy" :type="placing?'primary':'default'" data-testid="p09-place" @click="placing=!placing">
            {{ placing ? t('取消布点','Cancel placement') : mode==='gis' ? t('在 GIS 上布点','Place on GIS') : t('在模型上布点','Place on model') }}
          </ElButton>
        </div>
        <div class="case-row">
          <ElButton :disabled="!telemetryReady || !canPreview || raw == null" :loading="busy" size="small" data-testid="p09-preview" @click="submit('preview')">
            {{ t('预览报文换算', 'Preview message conversion') }}
          </ElButton>
          <ElButton type="primary" size="small" :loading="busy" :disabled="!bindingReady || !canWrite"
            :aria-describedby="placementMessage ? 'p09-placement-required' : undefined" data-testid="p09-submit" @click="submit('unify')">
            {{ t('提交关联', 'Submit binding') }}
          </ElButton>
        </div>
      </div>
      <div class="binding-stage">
        <div class="binding-viewport">
        <OfficialFbxViewport ref="viewport" v-show="mode==='model'" catalog-parts :placing="placing" :marker-position="inModel" @catalog="readyParts" @place="placeModel" @miss="miss" :key="`${project.currentProjectId}-${profile.assetId}`" immersive viewport-id="p09-geometry"
          :enable-gis-basemap="!isWater" :gis-placement="sceneProfile.gisPlacement"
          :layers="sceneProfile.modelLayers" :allowed-ids="profile.objects" :colors="colors" :selected="selected"
          :view-angle="0" :pick-labels="pickLabels" :marker-label="markerLabel" @pick="pickModel" @ready="value => anchors = value" />
        <GeographicProjectView v-if="mode==='gis'" mode="map" immersive :placing="placing" :marker="coordinate" :point-label="pointId" @place="placeGis" @miss="miss" />
        <p v-if="placing" class="placement-guide" role="status">{{ mode === 'gis'
          ? t('在地图上点选位置。', 'Pick a location on the map.')
          : t('在构件表面点选位置。', 'Pick a point on the component surface.') }}</p>
        <FloatingGlassWing v-model:collapsed="leftCollapsed" class="binding-points" :title="t('测点列表', 'Measurement points')" data-testid="p09-point">
          <PointDirectory :key="project.currentProjectId" :entries="directory" :controls="directoryControls" :selected="pointId"
            :loading="catalogLoading || pageDirectory.loading.value" :issue="catalogIssue || pageDirectory.error.value" :disabled="busy" @select="usePoint" @retry="generation++; pageDirectory.reload()" />
        </FloatingGlassWing>
        </div>
        <FloatingGlassWing v-model:collapsed="rightCollapsed" class="binding-settings" side="right" :title="t('绑定设置', 'Binding settings')">
          <details class="component-directory" data-testid="p09-part">
            <summary>
              {{ t('模型与构件', 'Models and components') }}
              <span :title="modelPart?.label" data-is3-source-label>{{ partKey || parts.length }}</span>
            </summary>
            <ElInput v-model="partSearch" size="small" clearable data-testid="p09-part-search"
              :aria-label="t('搜索构件或模型', 'Search component or model')" :placeholder="t('搜索构件或模型', 'Search component or model')" />
            <ul v-if="matchingParts.length" class="component-list">
              <li v-for="part in matchingParts" :key="part.key">
                <button type="button" :aria-pressed="partKey === part.key" :disabled="busy"
                  :title="part.label" data-is3-source-label @click="choosePart(part.key)">
                  <strong>{{ part.label }}</strong><small>{{ part.assetId }} · v{{ part.version }}</small>
                </button>
              </li>
            </ul>
            <p v-else class="case-caption" role="status">{{ parts.length
              ? t('没有匹配的构件。', 'No matching components.')
              : t('暂无可选构件。', 'No components are available.') }}</p>
          </details>
          <ElForm label-position="top" size="small" class="binding-form" @submit.prevent="submit('unify')">
            <ElFormItem :label="t('产品与版本','Product and version')"><ElSelect v-model="productKey" :disabled="!canWrite || busy">
              <ElOption v-for="item in workspace?.products" :key="productValue(item)" :value="productValue(item)" :label="item.productId+' @ '+item.version"/>
            </ElSelect></ElFormItem>
            <ElFormItem :label="t('网关', 'Gateway')"><ElInput v-model.trim="gateway" :disabled="!canWrite || busy" required /></ElFormItem>
            <ElFormItem :label="t('设备', 'Device')"><ElInput v-model.trim="device" :disabled="!canWrite || busy" required /></ElFormItem>
            <ElFormItem :label="t('通道', 'Channel')"><ElInput v-model.trim="channel" :disabled="!canWrite || busy" required /></ElFormItem>
            <ElFormItem v-if="template" :label="t('试采样本', 'Sample value') + ' (' + template.sourceUnit + ')'">
              <ElInputNumber v-model="raw" :step=".01" :controls="false"
                :disabled="!canPreview || busy || !pointId" data-testid="p09-raw" />
            </ElFormItem>
          </ElForm>
          <p v-if="placementMessage" id="p09-placement-required" class="case-caption" role="status" data-testid="p09-placement-required">{{ placementMessage }}</p>
          <div class="binding-summary" :aria-label="t('关联详情与规则', 'Binding details and rules')">
          <ElDescriptions :column="1" size="small">
            <ElDescriptionsItem :label="t('选中构件', 'Selected component')"><span data-testid="p09-component">{{ componentId || '—' }}</span></ElDescriptionsItem>
            <ElDescriptionsItem :label="t('台账测点', 'Registered point')">{{ pointId || '—' }}</ElDescriptionsItem>
            <ElDescriptionsItem :label="t('产品样本', 'Product sample')">{{ product?.productId ?? '—' }}</ElDescriptionsItem>
            <ElDescriptionsItem :label="t('坐标基准', 'Coordinate reference')">
              {{ coordinate?.crs ?? '—' }}
            </ElDescriptionsItem>
            <ElDescriptionsItem v-if="coordinate" :label="t('落点坐标','Placement coordinates')">{{ coordinate.e.toFixed(3) }} / {{ coordinate.n.toFixed(3) }} / {{ coordinate.u.toFixed(3) }}</ElDescriptionsItem>
          </ElDescriptions>
          <ElButton v-if="staleBinding" size="small" :loading="busy" data-testid="p09-reload-binding" @click="reloadBinding">{{ t('重新载入绑定','Reload binding') }}</ElButton>
          <BindingRevisionHistory v-if="channelBinding" :key="channelBinding.bindingId" :binding="channelBinding" />
          <p v-if="sample" data-testid="p09-value">
            {{ sample.pointId }} · {{ sample.rawValue ?? '—' }} {{ sample.rawUnit }} → {{ measurementText(sample.value, precision) }} {{ sample.unit }}
            <ElTag v-if="rule" size="small" :type="rule.alarmLevel === 'High' ? 'danger' : rule.alarmLevel === 'Medium' ? 'warning' : 'success'" data-testid="p09-sample-level">
              {{ rule.alarmLevel === 'High' ? t('高','High') : rule.alarmLevel === 'Medium' ? t('中','Medium') : t('正常','Normal') }}
            </ElTag>
          </p>
          <div v-if="template" class="binding-rules">
            <ElTag v-for="item in selectedRules" :key="item.alarmLevel" size="small" effect="plain"
              :type="item.alarmLevel === 'High' ? 'danger' : item.alarmLevel === 'Medium' ? 'warning' : 'success'">
              {{ item.operator }} {{ measurementText(item.threshold, precision) }} {{ template.targetUnit }}
            </ElTag>
          </div>
          <p v-if="!catalogIssue && !catalogLoading && !product && canWrite && pointId" class="case-caption">
            {{ t('当前项目未登记可用的试采产品。', 'No registered product is available for sample collection.') }}
          </p>
          <ElAlert v-if="issue" :title="issue" type="error" :closable="false" data-testid="p09-error" />
          <div v-if="saved || marker" class="case-stack" data-testid="p09-result">
            <ElTag type="success">{{ marker?.bindingId ?? saved?.bindingId }} · {{ t('关联已生效', 'Binding active') }}</ElTag>
            <div v-if="marker"><h3>{{ t('服务端下发载荷', 'Server dispatch payload') }} · {{ marker.suitgpMarkerId }}</h3>
              <pre>{{ JSON.stringify(marker.pythonDispatchSnakeCase, null, 2) }}</pre>
            </div>
          </div>
          </div>
        </FloatingGlassWing>
      </div>
    </section>
    </template>
  </article>
</template>

<style scoped>
.binding-page { display: flex; flex-direction: column; height: 100%; min-height: 395px; }
.binding-views { flex-wrap: wrap; gap: 6px; }
.binding-views .el-button { margin: 0; }
.binding-layout { display: flex; flex-direction: column; flex: 1; min-height: 0; border: 1px solid var(--line); border-radius: 7px; overflow: hidden; }
.binding-toolbar { padding: 5px 10px; display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 5px; background: var(--panel); border-bottom: 1px solid var(--line); }
.binding-toolbar .el-button { margin: 0; }
.binding-toolbar .case-row { min-width: 0; flex-wrap: wrap; gap: 6px; }
.binding-stage { position: relative; isolation: isolate; flex: 1; min-height: 0; display: flex; flex-direction: column; }
.binding-viewport { position: relative; min-width: 0; min-height: 340px; flex: 1; display: flex; }
.binding-points { width: min(248px, 34%); max-height: calc(100% - 78px); }
.binding-settings { max-height: calc(100% - 78px); }
.binding-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0 7px; }
.binding-form :deep(.el-form-item) { min-width: 0; margin-bottom: 6px; }
.binding-form :deep(.el-form-item:first-child) { grid-column: 1 / -1; }
.binding-form :deep(.el-input-number) { width: 100%; }
.binding-form :deep(.el-form-item__label) { font-size: var(--type-meta); margin-bottom: 2px; }
.component-directory, .binding-summary { margin-bottom: 6px; padding-block: 5px; border-bottom: 1px solid var(--line); }
.component-directory summary { font-weight: 600; font-size: var(--type-body); cursor: pointer; overflow-wrap: anywhere; }
.component-directory summary span { margin-inline-start: 4px; color: var(--accent); font-weight: 500; }
.component-directory .el-input { margin-block: 6px; }
.component-list { list-style: none; margin: 0; padding: 0; max-height: max(10rem, 40dvh); overflow: auto; }
.component-list button { display: grid; text-align: start; gap: 1px; width: 100%; padding: 4px 6px; border: 1px solid transparent;
  border-radius: 5px; color: var(--text); background: transparent; font: inherit; cursor: pointer; overflow-wrap: anywhere; }
.component-list button:hover { background: var(--panel-raised); }
.component-list button[aria-pressed='true'] { border-color: var(--line); background: var(--accent-soft); color: var(--accent); }
.component-list small { color: var(--muted); font-size: var(--type-meta); }
.binding-summary, .binding-summary :deep(.el-descriptions__cell) { overflow-wrap: anywhere; }
.binding-rules { display: flex; gap: 4px; flex-wrap: wrap; margin-block: 7px; }
.binding-stage .case-stack > .el-tag { height: auto; white-space: normal; overflow-wrap: anywhere; }
.binding-stage .case-stack pre { overflow: auto; max-width: 100%; font-size: var(--type-meta); }
.placement-guide { position: absolute; z-index: 2; inset-inline-start: 50%; inset-block-end: 64px; transform: translateX(-50%);
  width: max-content; max-width: calc(100% - 20px); padding: 4px 8px; margin: 0; background: var(--panel); color: var(--text);
  border: 1px solid var(--line); border-radius: 5px; font-size: var(--type-meta); pointer-events: none; text-align: center; }
@media (max-width: 720px) {
  .binding-page { height: auto; }
  .binding-viewport { min-height: max(340px, 60dvh); }
  .binding-points { width: min(232px, 65%); }
  .binding-settings { position: relative; width: auto; max-width: none; max-height: none; inset: auto; margin: 5px 6px; }
  .binding-settings.collapsed { width: auto; max-width: none; }
  .binding-settings .binding-form { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
