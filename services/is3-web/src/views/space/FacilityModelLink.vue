<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import type { ProjectSetup } from '../../stores/projectSetup'
import { useWorkbench } from '../../workbench/context'
import { assetCatalog, assetLabel, type FileMeta, type ListedObject } from '../projects/projectCatalog'
import { projectSceneProfile, type FacilityPlacementModel } from '../scenes/sceneProfiles'

const emit = defineEmits<{ close: [] }>()
const { api, auth, project, t } = useWorkbench()
const lifetime = new AbortController()
const facilities = ref<ListedObject[]>([])
const models = ref<FileMeta[]>([])
const facilityId = ref('')
const modelKey = ref('')
const search = ref('')
const loading = ref(false)
const loadFailed = ref(false)
const saving = ref(false)
const error = ref('')
const needsReload = ref(false)
const savedVersion = ref('')
const admin = computed(() => auth.session?.role === 'project_admin')
const profile = computed(() => project.setupDocument?.profile)
const explicit = computed(() => profile.value?.facilityPlacementModels?.find(row => row.facilityId === facilityId.value)?.model)
const current = computed(() => explicit.value
  ?? (profile.value?.surveyedFacility?.id === facilityId.value ? profile.value.surveyedFacility.model : undefined))
const ready = computed(() => project.setupReady && !project.setupLoading && !project.setupError && !!project.setupState
  && (!project.setupState.currentVersion || !!project.setupDocument))
const editable = computed(() => ready.value && admin.value && !loadFailed.value && !needsReload.value
  && !loading.value && !saving.value)
const keyOf = (model: FacilityPlacementModel['model']) => JSON.stringify([model.assetId, model.version])
const label = (model: FileMeta) => {
  const name = assetLabel(model)
  return (name === model.assetId ? name : name + ' · ' + model.assetId) + ' · v' + model.version
}
const selected = computed(() => models.value.find(model => keyOf(model) === modelKey.value))
const currentLabel = computed(() => {
  const model = current.value
  if (!model) return '—'
  const asset = models.value.find(row => keyOf(row) === keyOf(model))
  return asset ? label(asset) : model.assetId + ' · v' + model.version
})
const visible = computed(() => models.value.filter(model => keyOf(model) === modelKey.value
  || label(model).toLocaleLowerCase().includes(search.value.trim().toLocaleLowerCase())))
const canSave = computed(() => editable.value && !!facilityId.value && !!selected.value
  && (!explicit.value || modelKey.value !== keyOf(explicit.value)))

onMounted(readCatalog)
onBeforeUnmount(() => lifetime.abort())
watch(() => auth.sessionContext, () => emit('close'))
watch(facilityId, () => {
  modelKey.value = ''
  search.value = ''
  savedVersion.value = ''
  if (!needsReload.value) error.value = ''
})

function supported(model: FileMeta) {
  const type = model.mediaType.split(';', 1)[0].trim().toLowerCase()
  return ['model/gltf-binary', 'model/gltf+json', 'model/fbx', 'application/vnd.autodesk.fbx'].includes(type)
    || /\.(glb|gltf|fbx)$/i.test(model.fileName ?? '')
}

async function readCatalog() {
  if (loading.value || saving.value) return
  loading.value = true
  loadFailed.value = false
  try {
    const [objects, assets] = await Promise.all([
      api.json<ListedObject[]>('/objects', { signal: lifetime.signal }), assetCatalog(api, lifetime.signal),
    ])
    if (lifetime.signal.aborted) return
    facilities.value = objects.filter(row => row.kind === 'facility')
    models.value = assets.filter(supported)
    if (!facilities.value.some(row => row.objectId === facilityId.value)) facilityId.value = facilities.value[0]?.objectId ?? ''
  } catch {
    if (!lifetime.signal.aborted) loadFailed.value = true
  } finally {
    if (!lifetime.signal.aborted) loading.value = false
  }
}

async function reload() {
  error.value = ''
  modelKey.value = ''
  await Promise.all([project.reloadSetup(), readCatalog()])
  if (!lifetime.signal.aborted) needsReload.value = !ready.value
}

async function save() {
  const state = project.setupState
  const model = selected.value
  if (!canSave.value || !state || !model) return
  const configuration: ProjectSetup = JSON.parse(JSON.stringify(project.setupDocument ?? {
    schemaVersion: 2, profile: projectSceneProfile(project), runs: [],
  }))
  const id = facilityId.value
  configuration.profile.facilityPlacementModels = [
    ...(configuration.profile.facilityPlacementModels ?? []).filter(link => link.facilityId !== id),
    { facilityId: id, model: { assetId: model.assetId, version: model.version } },
  ]
  const version = 'facility-model-' + crypto.randomUUID()
  const options = { method: 'POST' as const, signal: lifetime.signal,
    body: { version, expectedGeneration: state.generation, configuration } }
  saving.value = true
  error.value = ''
  savedVersion.value = ''
  let publishing = false
  try {
    const report = await api.json<components['schemas']['SetupCheck']>('/project-setup/preview', options)
    if (lifetime.signal.aborted) return
    if (!report.valid) {
      error.value = report.issues.map(issue => issue.message).join(' · ')
        || t('关联未通过工程配置预检。', 'The model link did not pass configuration checks.')
      return
    }
    publishing = true
    await api.json('/project-setup/publications', options)
    if (lifetime.signal.aborted) return
    await project.reloadSetup()
    if (lifetime.signal.aborted) return
    if (!ready.value || !explicit.value || keyOf(explicit.value) !== keyOf(model)) {
      needsReload.value = true
      error.value = t('关联已发布，请重新读取当前修订核对生效版本。', 'The link was published. Reload the current revision to check the active version.')
    } else {
      savedVersion.value = version
    }
  } catch (failure) {
    if (lifetime.signal.aborted) return
    const status = failure instanceof PlatformError ? failure.status : 0
    needsReload.value = status === 409 || publishing && (status === 0 || status >= 500)
    error.value = status === 409
      ? t('工程配置已更新，请重新读取并确认模型版本。', 'Project configuration changed. Reload and confirm the model version.')
      : needsReload.value
        ? t('暂时无法确认发布结果，请重新读取工程配置。', 'The publication result could not be confirmed. Reload the project configuration.')
        : failure instanceof PlatformError ? failure.message : t('设施模型关联保存失败，请重试。', 'The model link could not be saved. Try again.')
  } finally {
    if (!lifetime.signal.aborted) saving.value = false
  }
}
</script>

<template>
  <ElDialog :model-value="true" :title="t('设施模型关联', 'Link a facility model')" width="min(35rem, calc(100% - 2rem))"
    :show-close="!saving" :close-on-click-modal="false" :close-on-press-escape="!saving" @close="emit('close')">
    <div class="facility-model-form" data-testid="p02-facility-model-form">
      <p>{{ t('该设施直属测点会使用所选版本布点。模拟回放使用已核验的模型版本。',
        'Direct measurement points use this version for placement. Simulation playback uses its verified model version.') }}</p>
      <ElAlert v-if="!admin" type="info" :closable="false"
        :title="t('工程与数据管理员可保存设施模型关联。', 'Project and data administrators can save facility model links.')" />
      <ElForm label-position="top">
        <ElFormItem :label="t('工程设施', 'Facility')">
          <ElSelect v-model="facilityId" filterable :disabled="saving || loadFailed || !facilities.length" :loading="loading"
            data-testid="p02-facility" :placeholder="t('请选择工程设施', 'Select a facility')">
            <ElOption v-for="item in facilities" :key="item.objectId" :value="item.objectId" :label="item.name + ' (' + item.objectId + ')'" />
          </ElSelect>
        </ElFormItem>
        <dl><dt>{{ t('当前布点模型', 'Current placement model') }}</dt><dd data-testid="p02-current-facility-model">{{ currentLabel }}</dd></dl>
        <ElFormItem :label="t('查找已登记的模型', 'Find a registered model')">
          <ElInput v-model="search" clearable :disabled="!editable || !facilityId || !models.length"
            :placeholder="t('按名称、资产编号或版本搜索', 'Search name, asset ID, or version')" data-testid="p02-facility-model-search" />
        </ElFormItem>
        <ElFormItem :label="t('模型资产与版本', 'Model asset and version')">
          <ElSelect v-model="modelKey" :disabled="!editable || !facilityId || !models.length" :loading="loading"
            :placeholder="t('请选择模型和版本', 'Select a model and version')" data-testid="p02-facility-model-version">
            <ElOption v-for="item in visible" :key="keyOf(item)" :value="keyOf(item)" :label="label(item)" />
          </ElSelect>
        </ElFormItem>
      </ElForm>
      <ElAlert v-if="loadFailed" type="error" :closable="false" :title="t('设施或模型目录读取失败。', 'Could not load facilities or model versions.')">
        <ElButton size="small" @click="readCatalog">{{ t('重试', 'Retry') }}</ElButton>
      </ElAlert>
      <p v-else-if="!loading && !facilities.length" role="status">{{ t('当前工程暂无已登记设施。', 'This project has no registered facilities.') }}</p>
      <p v-else-if="!loading && !models.length" role="status">
        {{ t('暂无可用的已登记模型。', 'No registered models are available.') }}
        <RouterLink :to="{ name: 'P06' }">{{ t('查看受控文件资产库', 'Open the controlled file library') }}</RouterLink>
      </p>
      <ElAlert v-if="error || admin && !ready && !project.setupLoading" type="error" :closable="false" data-testid="p02-facility-model-error"
        :title="error || t('当前工程配置暂不可读。', 'The current project configuration is unavailable.')">
        <ElButton v-if="needsReload || !ready" size="small" :disabled="saving || loading" @click="reload">{{ t('重新读取', 'Reload') }}</ElButton>
      </ElAlert>
      <ElAlert v-if="savedVersion" type="success" :closable="false" data-testid="p02-facility-model-saved"
        :title="t('设施模型关联已保存。', 'Facility model link saved.')" :description="savedVersion" />
    </div>
    <template #footer>
      <ElButton :disabled="saving" @click="emit('close')">{{ t('关闭', 'Close') }}</ElButton>
      <ElButton type="primary" :disabled="!canSave" :loading="saving" data-testid="p02-facility-model-save" @click="save">
        {{ t('保存关联', 'Save link') }}
      </ElButton>
    </template>
  </ElDialog>
</template>

<style scoped>
.facility-model-form { display: grid; gap: 12px; color: var(--text); }
.facility-model-form p, .facility-model-form dl { margin: 0; }
.facility-model-form dl { display: grid; grid-template-columns: minmax(0, 2fr) minmax(0, 3fr); gap: 8px; margin-bottom: 16px; }
.facility-model-form dt { color: var(--muted); }
.facility-model-form dd { margin: 0; overflow-wrap: anywhere; }
.facility-model-form :deep(.el-select) { width: 100%; }
.facility-model-form :deep(.el-alert .el-button) { margin-top: 8px; }
</style>
