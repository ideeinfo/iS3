<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { PlatformError } from '../../api/platformClient'
import { projectSceneProfile } from '../scenes/sceneProfiles'
import { geographicAssets } from '../scenes/geographicScene'
import { checkProjectSetup, ProjectSetupFieldError, type ProjectSetup } from '../../stores/projectSetup'

const props = defineProps<{ manage: boolean }>()
const { api, auth, project, t } = useWorkbench()
const state = computed(() => project.setupState)
const expanded = ref(false)
const version = ref('')
const enabled = ref<string[]>([])
const resource = ref('')
const files = ref<components['schemas']['FileMeta'][]>([])
const report = ref<components['schemas']['SetupCheck']>()
const error = ref('')
const importError = ref('')
const busy = ref(false)
const input = ref<ProjectSetup>()
const signal = new AbortController()
onBeforeUnmount(() => signal.abort())
const known = computed(() => [...new Set(['scene','iot','analysis','flood','comparison','twin', ...(state.value?.capabilities ?? []), ...Object.keys(input.value?.workflows ?? {}).filter(key => key in featureNames), ...Object.keys(input.value?.capabilities ?? {})])])
const models = computed(() => files.value.filter(file => /^(model\/|application\/octet-stream)/.test(file.mediaType)))
const keyOf = (file: { assetId: string; version: string }) => JSON.stringify([file.assetId,file.version])
const canEdit = computed(() => props.manage && !!state.value)
const featureNames: Record<string,[string,string]> = {
  scene:['三维场景','3D scene'], iot:['物联接入','Telemetry'], analysis:['计算与复演','Analysis and replay'],
  flood:['洪水回放','Flood replay'], comparison:['结果比对','Comparison'], twin:['孪生装配','Twin assembly'],
  duty:['应急协同','Emergency workflows'], offline:['车载离线与回传','Offline transfer'], blueprint:['智能体配置蓝图','Configuration blueprint'],
}
function featureLabel(code: string) { return featureNames[code] ? t(...featureNames[code]) : code }
function reset() {
  importError.value = ''
  input.value = project.setupDocument
  version.value = ''
  enabled.value = [...(state.value?.capabilities ?? [])]
  const layer = input.value?.profile.modelLayers.find(item => item.role === 'interactive')
  resource.value = layer?.version ? keyOf(layer) : ''
  report.value = undefined
  error.value = ''
}
watch(() => [state.value?.generation, project.setupDocument], reset, { immediate: true })
watch([version, enabled, resource], () => { report.value = undefined; error.value = '' }, { deep: true })
watch(expanded, async value => {
  if (!value || !props.manage || files.value.length || !auth.session?.allowedRoles.includes('project_admin')) return
  try { files.value = await api.json('/open/assets', { signal: signal.signal }) }
  catch (e) { if (!signal.signal.aborted) error.value = failure(e) }
})
function failure(e: unknown) {
  if (e instanceof ProjectSetupFieldError) return t('缺少有效的工程配置字段','Invalid project configuration field') + ' · ' + e.field
  return e instanceof PlatformError ? [e.message, ...e.fields].join(' · ') : t('操作失败，请重试。','Operation failed. Try again.')
}
function draft(): ProjectSetup {
  if (!input.value && !project.activeProject?.caseId?.trim()) throw new ProjectSetupFieldError('profile.caseId')
  const next: ProjectSetup = JSON.parse(JSON.stringify(input.value ?? {
    schemaVersion: 2, profile: projectSceneProfile(project), runs: [],
  }))
  next.capabilities = Object.fromEntries(known.value.map(key => [key,enabled.value.includes(key)]))
  if (resource.value) {
    const [assetId, version] = JSON.parse(resource.value) as [string,string]
    const layers = [...next.profile.modelLayers]
    const index = layers.findIndex(layer => layer.role === 'interactive')
    if (index >= 0) layers[index] = { ...layers[index],assetId,version }
    else layers.push({ id:assetId, assetId, version, role:'interactive', labelZh:assetId, labelEn:assetId })
    next.profile.modelLayers = layers
    next.profile.registration.primaryAssetId = assetId
    next.profile.registration.primaryVersion = version
  }
  return next
}
const change = () => ({ version:version.value.trim(), expectedGeneration:state.value?.generation ?? 0, configuration:draft() })
async function preview() {
  if (!canEdit.value || busy.value || importError.value || !version.value.trim()) return
  busy.value = true; error.value = ''; report.value = undefined
  try { report.value = await api.json('/project-setup/preview', { method:'POST', body:change(), signal:signal.signal }) }
  catch (e) { if (!signal.signal.aborted) error.value = failure(e) }
  finally { busy.value = false }
}
async function publish(previous?: string) {
  if (!canEdit.value || busy.value || (!previous && !report.value?.valid)) return
  busy.value = true; error.value = ''
  const body = previous ? {version:previous, expectedGeneration:state.value?.generation ?? 0} : change()
  try {
    await api.json('/project-setup/publications', { method:'POST', body, signal:signal.signal })
    await project.reloadSetup()
  } catch (e) { if (!signal.signal.aborted) error.value = failure(e) }
  finally { busy.value = false }
}
async function choose(event: Event) {
  const el = event.target as HTMLInputElement
  const file = el.files?.[0]; el.value = ''
  if (!file) return
  report.value = undefined
  busy.value = true
  try {
    const next = checkProjectSetup(JSON.parse(await file.text()))
    if (signal.signal.aborted) return
    input.value = next
    const layer = next.profile.modelLayers.find(item => item.role === 'interactive')
    resource.value = layer?.version ? keyOf(layer) : ''
    const inferred = new Set(['scene', ...(next.runs.length ? ['analysis'] : []),
      ...(['iot','flood','comparison','twin'] as const).filter(key => next[key]),
      ...(['offline','blueprint','duty'] as const).filter(key => next.workflows?.[key])])
    for (const [key, active] of Object.entries(next.capabilities ?? {})) {
      if (active) inferred.add(key)
      else inferred.delete(key)
    }
    enabled.value = Array.from(inferred)
    importError.value = ''; error.value = ''
  } catch (e) {
    importError.value = e instanceof ProjectSetupFieldError ? failure(e) : t('请选择有效的工程配置 JSON。','Choose a valid project configuration JSON file.')
  } finally { busy.value = false }
}
function download() {
  if (!project.setupDocument) return
  const url = URL.createObjectURL(new Blob([JSON.stringify(project.setupDocument,null,2)],{type:'application/json'}))
  const a = document.createElement('a'); a.href=url; a.download='project-setup.json'; a.click()
  window.setTimeout(() => URL.revokeObjectURL(url),1000)
}
</script>

<template>
  <ElCard shadow="never" data-testid="p01-setup">
    <div class="case-row">
      <strong>{{ t('工程配置修订','Project configuration') }}</strong>
      <ElTag effect="plain">{{ state?.currentVersion ?? t('尚未发布','Unpublished') }}</ElTag>
      <ElButton size="small" :aria-expanded="expanded" @click="expanded=!expanded">{{ expanded ? t('收起','Collapse') : t('查看配置','View configuration') }}</ElButton>
    </div>
    <div v-if="expanded" class="case-stack revision-fields">
      <p v-if="!canEdit">{{ t('已启用能力','Enabled capabilities') }} · {{ state?.capabilities.map(featureLabel).join(' / ') || '—' }}</p>
      <ElForm v-else label-position="top" :disabled="busy" @submit.prevent="preview">
        <ElFormItem :label="t('配置版本','Revision')"><ElInput v-model="version" maxlength="64" data-testid="setup-version" /></ElFormItem>
        <ElFormItem :label="t('启用能力','Enabled capabilities')"><ElCheckboxGroup v-model="enabled">
          <ElCheckbox v-for="key in known" :key="key" :value="key">{{ featureLabel(key) }}</ElCheckbox>
        </ElCheckboxGroup></ElFormItem>
        <ElFormItem :label="t('模型资产与版本','Model asset and version')"><ElSelect v-model="resource" filterable>
          <ElOption v-for="file in models" :key="keyOf(file)" :value="keyOf(file)" :label="file.assetId+' @ '+file.version" />
        </ElSelect></ElFormItem>
        <ElFormItem :label="t('导入工程配置 JSON','Import configuration JSON')"><input type="file" accept=".json,application/json" @change="choose" /></ElFormItem>
        <div class="case-row">
          <ElButton :disabled="!version.trim() || !!importError" native-type="submit" data-testid="setup-preview">{{ t('预检配置','Validate') }}</ElButton>
          <ElButton type="primary" :disabled="!report?.valid" data-testid="setup-publish" @click="publish()">{{ t('发布修订','Publish revision') }}</ElButton>
        </div>
      </ElForm>
      <ElButton v-if="project.setupDocument" size="small" @click="download">{{ t('导出当前配置','Export active configuration') }}</ElButton>
      <ElAlert v-if="importError || error" :title="importError || error" type="error" :closable="false" role="alert" />
      <ElAlert v-if="report?.valid" :title="t('配置与资产引用通过预检。','Configuration and asset references passed validation.')" type="success" :closable="false" />
      <ul v-if="report?.issues.length"><li v-for="issue in report.issues" :key="issue.field+issue.message">{{ issue.field }} · {{ issue.message }}</li></ul>
      <div v-if="state?.history.length">
        <strong>{{ t('修订记录','Revision history') }}</strong>
        <div v-for="(entry,i) in state.history" :key="i" class="case-row">
          <code>{{ entry.version }}</code><span>{{ entry.author }} · {{ entry.publishedAt }}</span>
          <ElButton v-if="canEdit && entry.version !== state.currentVersion" link :disabled="busy" @click="publish(entry.version)">{{ t('切换到此修订','Activate revision') }}</ElButton>
        </div>
      </div>
    </div>
  </ElCard>
</template>

<style scoped>
.revision-fields { margin-top:12px; align-items:start; }
.revision-fields .el-form { width:min(100%, 44rem); }
</style>
