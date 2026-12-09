<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { PlatformError } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'
import type { ProjectSetup } from '../../stores/projectSetup'
import { useWorkbench } from '../../workbench/context'
import type { ListedObject } from '../projects/projectCatalog'
import { projectSceneProfile } from '../scenes/sceneProfiles'
import { versionKey, type SelectedModel } from './modelDirectory'

const props = defineProps<{ model: SelectedModel }>()
const emit = defineEmits<{ close: [] }>()
const { api, auth, project, t } = useWorkbench()
const lifetime = new AbortController()
const facilities = ref<ListedObject[]>([])
const facilityId = ref('')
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
const sameVersion = computed(() => !!current.value && versionKey(current.value) === versionKey(props.model))
const replacing = computed(() => !!current.value && !sameVersion.value)
const canSave = computed(() => editable.value && !!facilityId.value && !sameVersion.value)

onMounted(readCatalog)
onBeforeUnmount(() => lifetime.abort())
watch(() => auth.sessionContext, () => emit('close'))
watch(facilityId, () => {
  savedVersion.value = ''
  if (!needsReload.value) error.value = ''
})

async function readCatalog() {
  if (loading.value || saving.value) return
  loading.value = true
  loadFailed.value = false
  try {
    const objects = await api.json<ListedObject[]>('/objects', { signal: lifetime.signal })
    if (lifetime.signal.aborted) return
    facilities.value = objects.filter(row => row.kind === 'facility')
    if (!facilities.value.some(row => row.objectId === facilityId.value)) facilityId.value = ''
  } catch {
    if (!lifetime.signal.aborted) loadFailed.value = true
  } finally {
    if (!lifetime.signal.aborted) loading.value = false
  }
}

async function reload() {
  error.value = ''
  await Promise.all([project.reloadSetup(), readCatalog()])
  if (!lifetime.signal.aborted) needsReload.value = !ready.value
}

async function save() {
  const state = project.setupState
  const model = props.model
  if (!canSave.value || !state) return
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
    if (!ready.value || !explicit.value || versionKey(explicit.value) !== versionKey(model)) {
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
      ? t('工程配置已更新，请重新读取并核对设施关联。', 'Project configuration changed. Reload and review the facility link.')
      : needsReload.value
        ? t('暂时无法确认发布结果，请重新读取工程配置。', 'The publication result could not be confirmed. Reload the project configuration.')
        : failure instanceof PlatformError ? failure.message : t('设施模型关联保存失败，请重试。', 'The model link could not be saved. Try again.')
  } finally {
    if (!lifetime.signal.aborted) saving.value = false
  }
}
</script>

<template>
  <ElDialog :model-value="true" :title="t('设施布点模型', 'Facility placement model')" width="min(35rem, calc(100% - 2rem))"
    :show-close="!saving" :close-on-click-modal="false" :close-on-press-escape="!saving" @close="emit('close')">
    <div class="facility-model-form" data-testid="p02-facility-model-form">
      <div class="selected-model" data-testid="p02-selected-facility-model">
        <small>{{ t('已选模型', 'Selected model') }}</small>
        <strong>{{ t(model.labelZh, model.labelEn) }}</strong>
        <code>{{ model.assetId }} · v{{ model.version }}</code>
      </div>
      <p v-if="!admin" class="case-caption">{{ t('仅工程与数据管理员可保存关联。', 'Only project and data administrators can save links.') }}</p>
      <ElForm label-position="top" @submit.prevent>
        <ElFormItem :label="t('目标设施', 'Target facility')">
          <ElSelect v-model="facilityId" filterable :disabled="saving || loading || loadFailed || needsReload || !facilities.length"
            :loading="loading" data-testid="p02-facility" :placeholder="t('请选择工程设施', 'Select a project facility')">
            <ElOption v-for="item in facilities" :key="item.objectId" :value="item.objectId" :label="item.name + ' (' + item.objectId + ')'" />
          </ElSelect>
        </ElFormItem>
      </ElForm>
      <ElAlert v-if="loadFailed" type="error" :closable="false" :title="t('设施目录读取失败。', 'Could not load the facility catalog.')">
        <ElButton size="small" @click="readCatalog">{{ t('重试', 'Retry') }}</ElButton>
      </ElAlert>
      <p v-else-if="loading" role="status">{{ t('正在读取设施…', 'Loading facilities…') }}</p>
      <p v-else-if="!facilities.length" role="status">{{ t('当前工程暂无已登记设施。', 'This project has no registered facilities.') }}</p>
      <ElAlert v-if="error || !ready && !project.setupLoading" type="error" :closable="false" data-testid="p02-facility-model-error"
        :title="error || t('当前工程配置暂不可读。', 'The current project configuration is unavailable.')">
        <ElButton v-if="needsReload || !ready" size="small" :disabled="saving || loading" @click="reload">{{ t('重新读取', 'Reload') }}</ElButton>
      </ElAlert>
      <div v-else-if="facilityId && ready && !loading && !loadFailed" class="link-effect" role="status" data-testid="p02-link-effect">
        <span v-if="savedVersion" data-testid="p02-facility-model-saved">{{ t('关联已保存。', 'Link saved.') }}</span>
        <span v-else-if="sameVersion">{{ t('该设施已使用此版本，无需保存。', 'This facility already uses this version.') }}</span>
        <template v-else-if="current">
          <strong>{{ t('将替换该设施的布点模型', 'Replace the facility’s placement model') }}</strong>
          <div class="version-change"><code data-testid="p02-current-facility-model">{{ current.assetId }} · v{{ current.version }}</code>
            <span aria-hidden="true">→</span><code>{{ model.assetId }} · v{{ model.version }}</code></div>
          <span class="case-caption">{{ t('已在原模型表面布置的测点需要重新布点。', 'Points placed on the previous model surface will need to be placed again.') }}</span>
        </template>
        <span v-else>{{ t('保存后，该设施的直属测点将使用此版本布点。', 'After saving, direct measurement points of this facility will use this version.') }}</span>
      </div>
    </div>
    <template #footer>
      <ElButton :disabled="saving" @click="emit('close')">{{ t('关闭', 'Close') }}</ElButton>
      <ElButton type="primary" :disabled="!canSave" :loading="saving" data-testid="p02-facility-model-save" @click="save">
        {{ replacing ? t('替换关联', 'Replace link') : t('保存关联', 'Save link') }}
      </ElButton>
    </template>
  </ElDialog>
</template>

<style scoped>
.facility-model-form { display: grid; gap: 14px; color: var(--text); }
.facility-model-form p, .facility-model-form :deep(.el-form-item) { margin: 0; }
.selected-model, .link-effect { display: grid; gap: 5px; overflow-wrap: anywhere; }
.selected-model { padding: 12px; border: 1px solid var(--line); border-radius: 6px; background: var(--el-fill-color-lighter); }
.selected-model small { color: var(--muted); }
.version-change { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.version-change code { min-width: 0; }
.facility-model-form :deep(.el-select) { width: 100%; }
.facility-model-form :deep(.el-alert .el-button) { margin-top: 8px; }
</style>
