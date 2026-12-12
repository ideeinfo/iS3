<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { PlatformError } from '../../api/platformClient'
import { projectSceneProfile, type SceneProfile } from '../scenes/sceneProfiles'
import {
  checkProjectSetup,
  ProjectSetupFieldError,
  validGeographicBounds,
  type GeographicBounds,
  type ProjectSetup,
  type ProjectSpatialExtent,
} from '../../stores/projectSetup'
import { buildDefaultExtent, deriveBoundsFromRadius, estimateAreaKm2 } from './spatialExtent'

type SetupDraftState = components['schemas']['SetupDraftState']
type SetupCheck = components['schemas']['SetupCheck']

const props = defineProps<{ manage: boolean; rootAreaId?: string }>()
const { api, auth, project, t } = useWorkbench()
const state = computed(() => project.setupState)
const activeProject = computed(() => project.activeProject)
const expanded = ref(false)
const version = ref('')
const studioMode = ref<SceneProfile['studioMode']>('cesium-layer-studio')
const sceneTitleZh = ref('')
const sceneTitleEn = ref('')
const homeKpiZh = ref('')
const homeKpiEn = ref('')
const extentEnabled = ref(true)
const extentMode = ref<'radius' | 'bounds'>('radius')
const radiusInput = ref('1200')
const boundsInput = ref<[string, string, string, string]>(['', '', '', ''])
const verticalDatumInput = ref('')
const elevationStatus = ref<'verified' | 'pending'>('pending')
const geoidOffsetInput = ref('')
const enabled = ref<string[]>([])
const resource = ref('')
const files = ref<components['schemas']['FileMeta'][]>([])
const report = ref<SetupCheck>()
const rollbackPreview = ref<{ version: string; report: SetupCheck }>()
const draftState = ref<SetupDraftState>()
const draftMessage = ref('')
const error = ref('')
const importError = ref('')
const busy = ref(false)
const input = ref<ProjectSetup>()
const signal = new AbortController()
onBeforeUnmount(() => signal.abort())

const known = computed(() => [
  ...new Set([
    'scene', 'iot', 'analysis', 'flood', 'comparison', 'twin',
    ...(state.value?.capabilities ?? []),
    ...Object.keys(input.value?.workflows ?? {}).filter(key => key in featureNames),
    ...Object.keys(input.value?.capabilities ?? {}),
  ]),
])
const models = computed(() => files.value.filter(file => /^(model\/|application\/octet-stream)/.test(file.mediaType)))
const keyOf = (file: { assetId: string; version: string }) => JSON.stringify([file.assetId, file.version])
const canEdit = computed(() => props.manage && !!state.value)
const featureNames: Record<string, [string, string]> = {
  scene: ['三维场景', '3D scene'],
  iot: ['物联接入', 'Telemetry'],
  analysis: ['计算与复演', 'Analysis and replay'],
  flood: ['洪水回放', 'Flood replay'],
  comparison: ['结果比对', 'Comparison'],
  twin: ['孪生装配', 'Twin assembly'],
  duty: ['应急协同', 'Emergency workflows'],
  offline: ['车载离线与回传', 'Offline transfer'],
  blueprint: ['智能体配置蓝图', 'Configuration blueprint'],
}
function featureLabel(code: string) {
  return featureNames[code] ? t(...featureNames[code]) : code
}

const resolvedBounds = computed<GeographicBounds | undefined>(() => {
  if (!extentEnabled.value) return undefined
  const spatial = activeProject.value?.spatial
  if (extentMode.value === 'radius') {
    if (!spatial) return undefined
    return deriveBoundsFromRadius(spatial.originLon, spatial.originLat, Number(radiusInput.value))
  }
  const parsed = boundsInput.value.map(item => Number(item.trim())) as GeographicBounds
  return validGeographicBounds(parsed) ? parsed : undefined
})

const estimatedKm2 = computed(() => estimateAreaKm2(resolvedBounds.value))

const effectiveRootArea = computed(() => props.rootAreaId || (project.currentProjectId ? `AREA-${project.currentProjectId}` : '—'))

const checklist = computed(() => {
  const spatial = activeProject.value?.spatial
  const hasExtent = Boolean(resolvedBounds.value || project.setupDocument?.geography?.extent || project.setupDocument?.geography?.scene)
  const hasModel = Boolean(resource.value || project.setupDocument?.profile.modelLayers.length)
  const published = Boolean(state.value?.currentVersion)
  return [
    {
      id: 'root',
      done: Boolean(spatial),
      label: t('根区域与空间原点', 'Root area & origin'),
      detail: spatial
        ? `${effectiveRootArea.value} · ${spatial.originLon.toFixed(4)}°E, ${spatial.originLat.toFixed(4)}°N`
        : t('等待读取空间基准', 'Loading spatial origin'),
      actionLabel: t('工程台账 (P05)', 'Registry (P05)'),
      to: { name: 'P05' },
    },
    {
      id: 'extent',
      done: hasExtent,
      label: t('工程范围与高程基准', 'Extent & vertical datum'),
      detail: resolvedBounds.value
        ? `${estimatedKm2.value.toFixed(2)} km² · ${verticalDatumInput.value || spatial?.verticalDatum || '—'} (${elevationStatus.value === 'verified' ? t('已核定', 'Verified') : t('待核', 'Pending')})`
        : t('请展开设置 WGS84 工程范围', 'Expand to define WGS84 extent'),
    },
    {
      id: 'mode',
      done: Boolean(studioMode.value),
      label: t('渲染模式与能力', 'Renderer & capabilities'),
      detail: `${studioMode.value} · ${enabled.value.length} ${t('项能力', 'capabilities')}`,
    },
    {
      id: 'assets',
      done: hasModel,
      optional: true,
      label: t('模型与底图资产（纯空间可选）', 'Models & basemaps (optional)'),
      detail: hasModel
        ? (resource.value ? JSON.parse(resource.value).join(' @ ') : `${project.setupDocument?.profile.modelLayers.length ?? 0} ${t('个图层', 'layers')}`)
        : t('纯空间工程可先发布范围，再前往 P06/P02 补充底图与模型', 'Spatial-only projects can publish first, then add assets in P06/P02'),
      actionLabel: t('数据与资产 (P06)', 'Assets (P06)'),
      to: { name: 'P06' },
    },
    {
      id: 'publish',
      done: published,
      label: t('生效修订发布', 'Active revision'),
      detail: published
        ? `${state.value?.currentVersion} (gen ${state.value?.generation ?? 0})`
        : t('尚未发布首版修订，预检通过后即可发布', 'Not published yet; validate and publish below'),
    },
  ]
})

function applyDocument(doc: ProjectSetup | undefined, revisionText?: string) {
  importError.value = ''
  input.value = doc
  const spatial = activeProject.value?.spatial
  const fallback = projectSceneProfile(project)
  const profile = doc?.profile ?? fallback
  const isBlank = !doc
  version.value = revisionText ?? ''
  studioMode.value = isBlank ? 'cesium-layer-studio' : profile.studioMode
  sceneTitleZh.value = isBlank
    ? (activeProject.value?.name ? `${activeProject.value.name}空间场景` : fallback.sceneTitleZh)
    : profile.sceneTitleZh
  sceneTitleEn.value = isBlank
    ? (activeProject.value?.nameEn ? `${activeProject.value.nameEn} Spatial Scene` : fallback.sceneTitleEn)
    : profile.sceneTitleEn
  homeKpiZh.value = profile.homePreview.kpiTitleZh
  homeKpiEn.value = profile.homePreview.kpiTitleEn

  const extent = doc?.geography?.extent
  if (extent) {
    extentEnabled.value = true
    extentMode.value = extent.mode ?? 'bounds'
    radiusInput.value = extent.radiusM != null ? String(extent.radiusM) : '1200'
    boundsInput.value = extent.bounds.map(n => String(n)) as [string, string, string, string]
    verticalDatumInput.value = extent.verticalDatum ?? spatial?.verticalDatum ?? ''
    elevationStatus.value = extent.elevationStatus ?? 'pending'
    geoidOffsetInput.value = extent.geoidOffsetM != null ? String(extent.geoidOffsetM) : ''
  } else if (isBlank && spatial) {
    const initial = buildDefaultExtent(spatial.originLon, spatial.originLat, spatial.verticalDatum)
    extentEnabled.value = true
    extentMode.value = 'radius'
    radiusInput.value = String(initial.radiusM ?? 1200)
    boundsInput.value = initial.bounds.map(n => String(n)) as [string, string, string, string]
    verticalDatumInput.value = initial.verticalDatum ?? spatial.verticalDatum
    elevationStatus.value = 'pending'
    geoidOffsetInput.value = ''
  } else {
    extentEnabled.value = false
    verticalDatumInput.value = spatial?.verticalDatum ?? ''
    elevationStatus.value = 'verified'
    geoidOffsetInput.value = ''
  }

  if (doc?.capabilities) {
    const caps = new Set<string>(['scene'])
    for (const [k, v] of Object.entries(doc.capabilities)) {
      if (v) caps.add(k)
      else caps.delete(k)
    }
    enabled.value = Array.from(caps)
  } else {
    enabled.value = isBlank ? ['scene'] : [...(state.value?.capabilities ?? [])]
  }
  const layer = profile.modelLayers.find(item => item.role === 'interactive')
  resource.value = layer?.version ? keyOf(layer) : ''
  report.value = undefined
  rollbackPreview.value = undefined
  error.value = ''
}

const draftLoadedFor = ref('')
const draftConflict = ref(false)
let draftRead = 0
const draftQuery = () => ({ expectedDraftRevision: draftState.value?.draftRevision ?? 0 })

async function loadServerDraft(force = false) {
  if (!canEdit.value || !auth.session?.allowedRoles.includes('project_admin')) {
    draftState.value = undefined
    return
  }
  const key = `${activeProject.value?.projectId ?? ''}:${state.value?.generation ?? 0}`
  if (!force && draftLoadedFor.value === key) return
  draftLoadedFor.value = key
  const read = ++draftRead
  try {
    const loaded = await api.json<SetupDraftState>('/project-setup/draft', { signal: signal.signal })
    if (signal.signal.aborted || read !== draftRead || draftLoadedFor.value !== key) return
    draftConflict.value = false
    error.value = ''
    draftState.value = loaded
    if (force && !loaded.hasDraft) applyDocument(project.setupDocument)
    if (loaded.hasDraft && loaded.configuration) {
      try {
        const parsed = checkProjectSetup(loaded.configuration)
        applyDocument(parsed, loaded.revisionVersion ?? '')
        draftMessage.value = loaded.stale
          ? t('已加载服务端草稿，但线上已发布新修订，请核对或重置草稿。', 'Loaded server draft, but a newer active revision exists. Review or reset draft.')
          : t('已自动恢复上次保存的服务端草稿。', 'Restored previously saved server draft.')
      } catch {
        // Keep active baseline if stored draft is incompatible
      }
    }
  } catch (e) {
    if (!signal.signal.aborted && read === draftRead) {
      draftLoadedFor.value = ''
      error.value = failure(e)
    }
  }
}

watch(
  () => [state.value?.generation, project.setupDocument, activeProject.value?.projectId],
  () => {
    draftMessage.value = ''
    draftLoadedFor.value = ''
    draftConflict.value = false
    draftRead++
    draftState.value = undefined
    applyDocument(project.setupDocument)
    if (expanded.value || (state.value && !state.value.currentVersion)) {
      void loadServerDraft(true)
    }
  },
  { immediate: true },
)

watch(
  [version, studioMode, sceneTitleZh, sceneTitleEn, homeKpiZh, homeKpiEn, extentEnabled, extentMode, radiusInput, boundsInput, verticalDatumInput, elevationStatus, geoidOffsetInput, enabled, resource],
  () => {
    report.value = undefined
    error.value = ''
  },
  { deep: true },
)

watch(expanded, async value => {
  if (!value || !props.manage || !auth.session?.allowedRoles.includes('project_admin')) return
  void loadServerDraft()
  if (files.value.length) return
  try {
    files.value = await api.json('/open/assets', { signal: signal.signal })
  } catch (e) {
    if (!signal.signal.aborted) error.value = failure(e)
  }
})

function failure(e: unknown) {
  if (e instanceof PlatformError && e.code === 'DRAFT_CONFLICT') {
    draftConflict.value = true
    return t('草稿已由其他人更新。本地修改已保留，请先复制需要保留的内容，再读取最新草稿。', 'The draft changed. Local edits are intact. Copy your changes before reloading.')
  }
  if (e instanceof ProjectSetupFieldError) return t('缺少有效的工程配置字段', 'Invalid project configuration field') + ' · ' + e.field
  return e instanceof PlatformError ? [e.message, ...e.fields].join(' · ') : t('操作失败，请重试。', 'Operation failed. Try again.')
}

function syncBoundsFromRadius() {
  if (resolvedBounds.value) {
    boundsInput.value = resolvedBounds.value.map(n => String(n)) as [string, string, string, string]
  }
}

function onExtentModeChange(nextMode: string | number | boolean | undefined) {
  if (nextMode === 'bounds') syncBoundsFromRadius()
}

function buildExtentPayload(): ProjectSpatialExtent | undefined {
  if (!extentEnabled.value) return undefined
  const bounds = resolvedBounds.value
  if (!bounds) throw new ProjectSetupFieldError('geography.extent.bounds')
  const spatial = activeProject.value?.spatial
  const extent: ProjectSpatialExtent = {
    mode: extentMode.value,
    bounds,
    elevationStatus: elevationStatus.value,
  }
  if (spatial) {
    extent.centerLon = Number(spatial.originLon.toFixed(6))
    extent.centerLat = Number(spatial.originLat.toFixed(6))
  }
  if (extentMode.value === 'radius') {
    const r = Number(radiusInput.value)
    if (!Number.isFinite(r) || r < 50 || r > 500000) throw new ProjectSetupFieldError('geography.extent.radiusM')
    extent.radiusM = r
  }
  if (verticalDatumInput.value.trim()) extent.verticalDatum = verticalDatumInput.value.trim()
  if (geoidOffsetInput.value.trim()) {
    const offset = Number(geoidOffsetInput.value.trim())
    if (!Number.isFinite(offset)) throw new ProjectSetupFieldError('geography.extent.geoidOffsetM')
    extent.geoidOffsetM = offset
  }
  return extent
}

function draft(): ProjectSetup {
  if (!input.value && !project.activeProject?.caseId?.trim()) throw new ProjectSetupFieldError('profile.caseId')
  const baseProfile = projectSceneProfile(project)
  const next: ProjectSetup = JSON.parse(JSON.stringify(input.value ?? {
    schemaVersion: 2,
    profile: { ...baseProfile, studioMode: 'cesium-layer-studio' },
    runs: [],
  }))
  next.profile.studioMode = studioMode.value
  if (sceneTitleZh.value.trim()) next.profile.sceneTitleZh = sceneTitleZh.value.trim()
  if (sceneTitleEn.value.trim()) next.profile.sceneTitleEn = sceneTitleEn.value.trim()
  if (homeKpiZh.value.trim()) next.profile.homePreview.kpiTitleZh = homeKpiZh.value.trim()
  if (homeKpiEn.value.trim()) next.profile.homePreview.kpiTitleEn = homeKpiEn.value.trim()
  next.capabilities = Object.fromEntries(known.value.map(key => [key, enabled.value.includes(key)]))

  if (extentEnabled.value) {
    const extent = buildExtentPayload()
    next.geography = { ...(next.geography ?? {}), extent }
  } else if (next.geography?.extent) {
    const rest = { ...next.geography }
    delete rest.extent
    next.geography = Object.keys(rest).length ? rest : undefined
  }

  if (resource.value) {
    const [assetId, assetVer] = JSON.parse(resource.value) as [string, string]
    const layers = [...next.profile.modelLayers]
    const index = layers.findIndex(layer => layer.role === 'interactive')
    if (index >= 0) layers[index] = { ...layers[index], assetId, version: assetVer }
    else layers.push({ id: assetId, assetId, version: assetVer, role: 'interactive', labelZh: assetId, labelEn: assetId })
    next.profile.modelLayers = layers
    next.profile.registration.primaryAssetId = assetId
    next.profile.registration.primaryVersion = assetVer
  }
  return next
}

const change = () => ({ version: version.value.trim(), expectedGeneration: state.value?.generation ?? 0, configuration: draft() })

async function saveDraft() {
  if (!canEdit.value || busy.value || importError.value) return
  busy.value = true
  error.value = ''
  draftMessage.value = ''
  try {
    const saved = await api.json<SetupDraftState>('/project-setup/draft', {
      method: 'PUT', query: draftQuery(),
      body: {
        baseGeneration: state.value?.generation ?? 0,
        revisionVersion: version.value.trim(),
        configuration: draft(),
      },
      signal: signal.signal,
    })
    if (!signal.signal.aborted) {
      draftState.value = saved
      draftMessage.value = t('服务端草稿已保存，刷新或重新登录后自动恢复。', 'Server draft saved and will restore after refresh or re-login.')
      ElMessage.success(t('工程配置草稿已保存', 'Project setup draft saved'))
    }
  } catch (e) {
    if (!signal.signal.aborted) error.value = failure(e)
  } finally {
    busy.value = false
  }
}

async function resetDraft() {
  if (!canEdit.value || busy.value) return
  busy.value = true
  error.value = ''
  try {
    const cleared = await api.json<SetupDraftState>('/project-setup/draft', { method: 'DELETE', query: draftQuery(), signal: signal.signal })
    if (!signal.signal.aborted) {
      draftState.value = cleared
      applyDocument(project.setupDocument)
      draftMessage.value = t('草稿已重置为当前生效基线。', 'Draft reset to active baseline.')
    }
  } catch (e) {
    if (!signal.signal.aborted) error.value = failure(e)
  } finally {
    busy.value = false
  }
}

async function preview() {
  if (!canEdit.value || busy.value || importError.value || !version.value.trim()) return
  busy.value = true
  error.value = ''
  report.value = undefined
  rollbackPreview.value = undefined
  try {
    report.value = await api.json<SetupCheck>('/project-setup/preview', { method: 'POST', body: change(), signal: signal.signal })
  } catch (e) {
    if (!signal.signal.aborted) error.value = failure(e)
  } finally {
    busy.value = false
  }
}

async function previewRollback(targetVersion: string) {
  if (!canEdit.value || busy.value) return
  busy.value = true
  error.value = ''
  rollbackPreview.value = undefined
  try {
    const checked = await api.json<SetupCheck>('/project-setup/preview', {
      method: 'POST',
      body: { version: targetVersion, expectedGeneration: state.value?.generation ?? 0 },
      signal: signal.signal,
    })
    if (!signal.signal.aborted) rollbackPreview.value = { version: targetVersion, report: checked }
  } catch (e) {
    if (!signal.signal.aborted) error.value = failure(e)
  } finally {
    busy.value = false
  }
}

async function publish(previous?: string) {
  if (!canEdit.value || busy.value || (!previous && !report.value?.valid)) return
  busy.value = true
  error.value = ''
  const body = previous ? { version: previous, expectedGeneration: state.value?.generation ?? 0 } : change()
  try {
    await api.json('/project-setup/publications', { method: 'POST', query: draftQuery(), body, signal: signal.signal })
    rollbackPreview.value = undefined
    draftState.value = undefined
    await project.reloadSetup()
    ElMessage.success(previous
      ? t(`已切回历史修订 ${previous}`, `Activated revision ${previous}`)
      : t(`工程配置修订 ${version.value.trim()} 已发布生效`, `Revision ${version.value.trim()} published`))
  } catch (e) {
    if (!signal.signal.aborted) error.value = failure(e)
  } finally {
    busy.value = false
  }
}

async function choose(event: Event) {
  const el = event.target as HTMLInputElement
  const file = el.files?.[0]
  el.value = ''
  if (!file) return
  report.value = undefined
  busy.value = true
  try {
    const next = checkProjectSetup(JSON.parse(await file.text()))
    if (signal.signal.aborted) return
    applyDocument(next, version.value)
    const inferred = new Set(['scene', ...(next.runs.length ? ['analysis'] : []),
      ...(['iot', 'flood', 'comparison', 'twin'] as const).filter(key => next[key]),
      ...(['offline', 'blueprint', 'duty'] as const).filter(key => next.workflows?.[key])])
    for (const [key, active] of Object.entries(next.capabilities ?? {})) {
      if (active) inferred.add(key)
      else inferred.delete(key)
    }
    enabled.value = Array.from(inferred)
    importError.value = ''
    error.value = ''
  } catch (e) {
    importError.value = e instanceof ProjectSetupFieldError ? failure(e) : t('请选择有效的工程配置 JSON。', 'Choose a valid project configuration JSON file.')
  } finally {
    busy.value = false
  }
}

function download() {
  if (!project.setupDocument) return
  const url = URL.createObjectURL(new Blob([JSON.stringify(project.setupDocument, null, 2)], { type: 'application/json' }))
  const a = document.createElement('a')
  a.href = url
  a.download = 'project-setup.json'
  a.click()
  window.setTimeout(() => URL.revokeObjectURL(url), 1000)
}

function actionTagType(action: string): 'success' | 'danger' | 'warning' {
  if (action === 'added') return 'success'
  if (action === 'removed') return 'danger'
  return 'warning'
}

function actionLabel(action: string) {
  if (action === 'added') return t('新增', 'Added')
  if (action === 'removed') return t('移除', 'Removed')
  return t('变更', 'Changed')
}
</script>

<template>
  <ElCard shadow="never" data-testid="p01-setup">
    <div class="case-row setup-header">
      <div class="case-row">
        <strong>{{ t('工程配置修订', 'Project configuration') }}</strong>
        <ElTag :type="state?.currentVersion ? 'success' : 'warning'" effect="plain" data-testid="setup-active-version">
          {{ state?.currentVersion ? `${state.currentVersion} · gen ${state.generation}` : t('尚未发布', 'Unpublished') }}
        </ElTag>
        <ElTag v-if="draftState?.hasDraft" :type="draftState.stale ? 'danger' : 'primary'" size="small" data-testid="setup-draft-badge">
          {{ draftState.stale ? t('草稿基线冲突', 'Draft stale') : t('服务端草稿已保存', 'Server draft saved') }}
        </ElTag>
      </div>
      <ElButton size="small" :aria-expanded="expanded" data-testid="setup-toggle" @click="expanded = !expanded">
        {{ expanded ? t('收起', 'Collapse') : t('查看配置', 'View configuration') }}
      </ElButton>
    </div>

    <div class="checklist-grid" data-testid="setup-checklist">
      <div v-for="item in checklist" :key="item.id" class="check-tile">
        <div class="case-row check-tile-head">
          <strong class="check-title">{{ item.label }}</strong>
          <ElTag size="small" :type="item.done ? 'success' : item.optional ? 'info' : 'warning'" effect="plain">
            {{ item.done ? t('就绪', 'Ready') : item.optional ? t('可选', 'Optional') : t('待处理', 'Pending') }}
          </ElTag>
        </div>
        <p class="case-caption check-detail">{{ item.detail }}</p>
        <RouterLink v-if="item.to && item.actionLabel" :to="item.to" class="check-link">{{ item.actionLabel }}</RouterLink>
      </div>
    </div>

    <ElAlert
      v-if="draftState?.stale"
      type="warning"
      show-icon
      :closable="false"
      class="setup-alert"
      data-testid="setup-stale-alert"
      :title="t(`并发修订提示：草稿基于第 ${draftState.baseGeneration} 代保存，当前线上已更新至第 ${draftState.currentGeneration} 代。`, `Draft was saved on generation ${draftState.baseGeneration}, while active head is now generation ${draftState.currentGeneration}.`)"
    >
      <ElButton v-if="canEdit" size="small" @click="resetDraft">{{ t('以最新线上重置草稿', 'Reset to latest active') }}</ElButton>
    </ElAlert>

    <div v-if="expanded" class="case-stack revision-fields">
      <p v-if="!canEdit">{{ t('已启用能力', 'Enabled capabilities') }} · {{ state?.capabilities.map(featureLabel).join(' / ') || '—' }}</p>
      <ElForm v-else label-position="top" :disabled="busy" @submit.prevent="preview">
        <div class="form-grid-2">
          <ElFormItem :label="t('配置版本', 'Revision')">
            <ElInput v-model="version" maxlength="64" placeholder="spatial.1" data-testid="setup-version" />
          </ElFormItem>
          <ElFormItem :label="t('场景渲染模式', 'Scene renderer mode')">
            <ElSelect v-model="studioMode" data-testid="setup-studio-mode">
              <ElOption value="cesium-layer-studio" :label="t('通用图层场景 (cesium-layer-studio · 纯空间推荐)', 'Generic Cesium layer studio (spatial-only)')" />
              <ElOption value="composite-model-studio" :label="t('复合模型场景 (composite-model-studio)', 'Composite model studio')" />
              <ElOption value="cesium-flood-gate" :label="t('洪水核值场景 (cesium-flood-gate)', 'Cesium flood gate')" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('场景中文标题', 'Scene title (ZH)')">
            <ElInput v-model="sceneTitleZh" maxlength="80" data-testid="setup-title-zh" />
          </ElFormItem>
          <ElFormItem :label="t('场景英文标题', 'Scene title (EN)')">
            <ElInput v-model="sceneTitleEn" maxlength="100" data-testid="setup-title-en" />
          </ElFormItem>
        </div>

        <div class="extent-panel" data-testid="setup-extent">
          <div class="case-row extent-head">
            <ElCheckbox v-model="extentEnabled" data-testid="setup-extent-toggle">
              <strong>{{ t('配置 WGS84 工程空间范围与高程基准', 'Configure WGS84 project spatial extent & vertical datum') }}</strong>
            </ElCheckbox>
            <ElRadioGroup v-if="extentEnabled" v-model="extentMode" size="small" @change="onExtentModeChange">
              <ElRadioButton value="radius">{{ t('原点 + 半径', 'Origin + radius') }}</ElRadioButton>
              <ElRadioButton value="bounds">{{ t('矩形边界', 'WGS84 bounds') }}</ElRadioButton>
            </ElRadioGroup>
          </div>

          <div v-if="extentEnabled" class="extent-body">
            <div class="case-stack">
              <div v-if="extentMode === 'radius'" class="form-grid-2">
                <ElFormItem :label="t('覆盖半径 (m · 50–500000)', 'Radius (m)')">
                  <ElInput v-model="radiusInput" inputmode="decimal" data-testid="setup-extent-radius" />
                </ElFormItem>
                <ElFormItem :label="t('推导范围 [W, S, E, N]', 'Derived bounds [W, S, E, N]')">
                  <ElInput :model-value="resolvedBounds ? resolvedBounds.map(n => n.toFixed(4)).join(', ') : t('无效范围', 'Invalid')" readonly />
                </ElFormItem>
              </div>
              <div v-else class="form-grid-2">
                <ElFormItem :label="t('西经 West (°E)', 'West (°E)')"><ElInput v-model="boundsInput[0]" data-testid="setup-bound-west" /></ElFormItem>
                <ElFormItem :label="t('南纬 South (°N)', 'South (°N)')"><ElInput v-model="boundsInput[1]" data-testid="setup-bound-south" /></ElFormItem>
                <ElFormItem :label="t('东经 East (°E)', 'East (°E)')"><ElInput v-model="boundsInput[2]" data-testid="setup-bound-east" /></ElFormItem>
                <ElFormItem :label="t('北纬 North (°N)', 'North (°N)')"><ElInput v-model="boundsInput[3]" data-testid="setup-bound-north" /></ElFormItem>
              </div>
              <div class="form-grid-3">
                <ElFormItem :label="t('高程基准', 'Vertical datum')">
                  <ElInput v-model="verticalDatumInput" placeholder="EGM2008 / WGS84" data-testid="setup-extent-datum" />
                </ElFormItem>
                <ElFormItem :label="t('基准核定状态', 'Datum status')">
                  <ElSelect v-model="elevationStatus" data-testid="setup-elevation-status">
                    <ElOption value="pending" :label="t('待核（草稿）', 'Pending (draft)')" />
                    <ElOption value="verified" :label="t('已核定', 'Verified')" />
                  </ElSelect>
                </ElFormItem>
                <ElFormItem :label="t('geoidOffsetM (m，可选)', 'geoidOffsetM (m, optional)')">
                  <ElInput v-model="geoidOffsetInput" placeholder="0.00" inputmode="decimal" data-testid="setup-geoid-offset" />
                </ElFormItem>
              </div>
            </div>

            <div class="extent-schematic">
              <svg viewBox="0 0 200 120" role="img" :aria-label="t('工程空间范围示意图', 'Project extent preview')">
                <rect x="0" y="0" width="200" height="120" rx="4" class="schematic-bg" />
                <g class="schematic-grid">
                  <line x1="0" y1="30" x2="200" y2="30" />
                  <line x1="0" y1="60" x2="200" y2="60" />
                  <line x1="0" y1="90" x2="200" y2="90" />
                  <line x1="50" y1="0" x2="50" y2="120" />
                  <line x1="100" y1="0" x2="100" y2="120" />
                  <line x1="150" y1="0" x2="150" y2="120" />
                </g>
                <template v-if="resolvedBounds">
                  <rect x="44" y="24" width="112" height="72" rx="3" class="schematic-box" />
                  <circle cx="100" cy="60" r="4" class="schematic-origin" />
                  <text x="100" y="17" text-anchor="middle">N {{ resolvedBounds[3].toFixed(4) }}°</text>
                  <text x="100" y="112" text-anchor="middle">S {{ resolvedBounds[1].toFixed(4) }}°</text>
                  <text x="5" y="63">W {{ resolvedBounds[0].toFixed(3) }}°</text>
                  <text x="159" y="63">E {{ resolvedBounds[2].toFixed(3) }}°</text>
                </template>
              </svg>
              <div class="case-row extent-area-line">
                <span class="case-caption">{{ t('估算覆盖面积', 'Estimated area') }}</span>
                <strong data-testid="setup-extent-area">{{ resolvedBounds ? `${estimatedKm2.toFixed(2)} km²` : '—' }}</strong>
              </div>
            </div>
          </div>
        </div>

        <ElFormItem :label="t('启用能力', 'Enabled capabilities')">
          <ElCheckboxGroup v-model="enabled">
            <ElCheckbox v-for="key in known" :key="key" :value="key">{{ featureLabel(key) }}</ElCheckbox>
          </ElCheckboxGroup>
        </ElFormItem>

        <div class="form-grid-2">
          <ElFormItem :label="t('模型资产与版本', 'Model asset and version')">
            <ElSelect v-model="resource" filterable clearable :placeholder="t('纯空间工程可留空', 'Optional for spatial-only')">
              <ElOption v-for="file in models" :key="keyOf(file)" :value="keyOf(file)" :label="file.assetId + ' @ ' + file.version" />
            </ElSelect>
          </ElFormItem>
          <ElFormItem :label="t('导入工程配置 JSON', 'Import configuration JSON')">
            <input type="file" accept=".json,application/json" @change="choose" />
          </ElFormItem>
        </div>

        <div class="case-row action-row">
          <ElButton :disabled="!!importError" data-testid="setup-save-draft" @click="saveDraft">{{ t('保存草稿', 'Save draft') }}</ElButton>
          <ElButton data-testid="setup-reset-draft" @click="resetDraft">{{ t('重置草稿', 'Reset draft') }}</ElButton>
          <ElButton :disabled="!version.trim() || !!importError" native-type="submit" data-testid="setup-preview">{{ t('预检配置', 'Validate') }}</ElButton>
          <ElButton type="primary" :disabled="!report?.valid" data-testid="setup-publish" @click="publish()">{{ t('发布修订', 'Publish revision') }}</ElButton>
          <ElButton v-if="project.setupDocument" size="small" @click="download">{{ t('导出当前配置', 'Export active configuration') }}</ElButton>
        </div>
      </ElForm>

      <ElButton v-if="draftConflict" :disabled="busy" @click="loadServerDraft(true)">{{ t('放弃本地修改并读取最新草稿', 'Discard local edits and reload latest draft') }}</ElButton>
      <small v-if="draftState?.hasDraft">{{ t('修订', 'Revision') }} {{ draftState.draftRevision }} · {{ draftState.updatedBy }} · {{ draftState.updatedAt }}</small>
      <ElAlert v-if="draftMessage" :title="draftMessage" type="info" :closable="false" data-testid="setup-draft-notice" />
      <ElAlert v-if="importError || error" :title="importError || error" type="error" :closable="false" role="alert" />
      <ElAlert v-if="report?.valid" :title="t('配置与资产引用通过预检。', 'Configuration and asset references passed validation.')" type="success" :closable="false" />
      <ul v-if="report?.issues.length" class="issue-list">
        <li v-for="issue in report.issues" :key="issue.field + issue.message"><code>{{ issue.field }}</code> · {{ issue.message }}</li>
      </ul>

      <div v-if="report?.valid && report.changes?.length" class="diff-box" data-testid="setup-diff-table">
        <strong>{{ t('预检变更差异清单', 'Validation diff summary') }}</strong>
        <ElTable :data="report.changes" size="small" border>
          <ElTableColumn prop="group" :label="t('分组', 'Group')" width="110" />
          <ElTableColumn prop="id" :label="t('配置项', 'Item')" min-width="180" />
          <ElTableColumn :label="t('变更类型', 'Change')" width="100">
            <template #default="{ row }">
              <ElTag size="small" :type="actionTagType(row.action)">{{ actionLabel(row.action) }}</ElTag>
            </template>
          </ElTableColumn>
        </ElTable>
      </div>

      <div v-if="state?.history.length" class="history-box" data-testid="setup-history">
        <strong>{{ t('修订记录', 'Revision history') }}</strong>
        <div v-for="(entry, i) in state.history" :key="i" class="case-row history-row">
          <code>{{ entry.version }}</code>
          <ElTag v-if="entry.version === state.currentVersion" size="small" type="success" effect="plain">{{ t('当前生效', 'Active') }}</ElTag>
          <span class="case-caption">{{ entry.author }} · {{ entry.publishedAt }}</span>
          <template v-if="canEdit && entry.version !== state.currentVersion">
            <ElButton link size="small" :disabled="busy" :data-testid="`setup-preview-rollback-${entry.version}`" @click="previewRollback(entry.version)">
              {{ t('预检差异', 'Preview diff') }}
            </ElButton>
            <ElButton link type="primary" size="small" :disabled="busy" :data-testid="`setup-activate-${entry.version}`" @click="publish(entry.version)">
              {{ t('切换到此修订', 'Activate revision') }}
            </ElButton>
          </template>
        </div>

        <ElAlert
          v-if="rollbackPreview"
          type="warning"
          :closable="false"
          class="setup-alert"
          data-testid="setup-rollback-preview"
          :title="t(`切回修订 ${rollbackPreview.version} 预检结果：${rollbackPreview.report.valid ? '通过' : '存在问题'}（${rollbackPreview.report.changes?.length ?? 0} 项差异）`, `Rollback preview for ${rollbackPreview.version}: ${rollbackPreview.report.valid ? 'valid' : 'has issues'} (${rollbackPreview.report.changes?.length ?? 0} diffs)`)"
        >
          <ul v-if="rollbackPreview.report.changes?.length" class="issue-list">
            <li v-for="diff in rollbackPreview.report.changes" :key="diff.group + diff.id">
              <code>{{ diff.group }}/{{ diff.id }}</code> · {{ actionLabel(diff.action) }}
            </li>
          </ul>
          <div class="case-row" style="margin-top: 6px;">
            <ElButton type="primary" size="small" :disabled="!rollbackPreview.report.valid || busy" data-testid="setup-confirm-rollback" @click="publish(rollbackPreview.version)">
              {{ t('确认切回此修订', 'Confirm rollback') }}
            </ElButton>
            <ElButton size="small" @click="rollbackPreview = undefined">{{ t('取消', 'Cancel') }}</ElButton>
          </div>
        </ElAlert>
      </div>
    </div>
  </ElCard>
</template>

<style scoped>
.setup-header { justify-content: space-between; flex-wrap: wrap; gap: 8px; }
.checklist-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(185px, 1fr)); gap: 8px; margin-top: 10px; }
.check-tile { padding: 8px 10px; border: 1px solid var(--line); border-radius: 6px; background: var(--surface-subtle, transparent); display: flex; flex-direction: column; gap: 4px; }
.check-tile-head { justify-content: space-between; gap: 6px; }
.check-title { font-size: 12px; }
.check-detail { margin: 0; font-size: 11.5px; line-height: 1.4; }
.check-link { font-size: 11.5px; color: var(--accent); text-decoration: none; align-self: flex-start; }
.check-link:hover { text-decoration: underline; }
.setup-alert { margin-top: 10px; }
.revision-fields { margin-top: 12px; align-items: stretch; }
.revision-fields .el-form { width: 100%; }
.form-grid-2 { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
.form-grid-3 { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px; }
.extent-panel { padding: 10px 12px; border: 1px solid var(--line); border-radius: 6px; margin-bottom: 12px; }
.extent-head { justify-content: space-between; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; }
.extent-body { display: grid; grid-template-columns: minmax(0, 1.5fr) minmax(190px, 0.75fr); gap: 12px; align-items: start; }
.extent-schematic { border: 1px solid var(--line); border-radius: 6px; padding: 8px; }
.extent-schematic svg { width: 100%; height: 106px; display: block; }
.schematic-bg { fill: var(--surface-subtle, rgba(127, 140, 155, 0.08)); }
.schematic-grid line { stroke: var(--line); stroke-width: 0.7; stroke-dasharray: 3 3; }
.schematic-box { fill: var(--accent-soft); stroke: var(--accent); stroke-width: 1.8; }
.schematic-origin { fill: var(--accent); }
.extent-schematic text { font-size: 8.5px; fill: var(--muted); }
.extent-area-line { justify-content: space-between; margin-top: 4px; }
.action-row { flex-wrap: wrap; gap: 8px; }
.issue-list { margin: 6px 0 0; padding-left: 18px; font-size: 12px; }
.diff-box { display: grid; gap: 6px; }
.history-box { display: grid; gap: 6px; }
.history-row { flex-wrap: wrap; gap: 8px; }
@media (max-width: 760px) {
  .form-grid-2, .form-grid-3, .extent-body { grid-template-columns: 1fr; }
}
</style>
