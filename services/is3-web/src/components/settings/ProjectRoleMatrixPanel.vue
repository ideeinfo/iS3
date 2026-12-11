<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { r1Error } from '../../api/r1Errors'
import { useWorkbench } from '../../workbench/context'
import { conflictsWith, humanRoles, roleName, type AccessMember } from './accessRoles'
import type { components } from '../../generated/platform.openapi'

const { api, auth, project, t, sessionKey } = useWorkbench()
const members = ref<AccessMember[]>([])
const pending = ref(false)
const error = ref('')
const saving = ref('')
const selectedProject = computed(() => String(project.currentProjectId))
const draft = ref<Record<string, string[] | null>>({})
const roles = computed(() => [...humanRoles, ...new Set(members.value.flatMap(row =>
  (row.allowedRoles ?? []).filter(role => !(humanRoles as readonly string[]).includes(role))))])
const canEdit = computed(() => !!auth.session?.isPlatformAdmin || auth.session?.role === 'project_admin')

async function load(signal?: AbortSignal) {
  if (!canEdit.value || !selectedProject.value) return
  pending.value = true
  error.value = ''
  try {
    const data = await api.json<components['schemas']['ProjectMemberList']>('/project-members', { signal })
    if (signal?.aborted) return
    members.value = data.members
    draft.value = Object.fromEntries(data.members.map(row => [String(row.accountId), row.projectRoles ?? null]))
  } catch (failure) { if (!signal?.aborted) error.value = r1Error(failure, t) }
  finally { if (!signal?.aborted) pending.value = false }
}
watch(sessionKey, (_, __, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  void load(controller.signal)
}, { immediate: true })

function selected(row: AccessMember) {
  return draft.value[String(row.accountId)] ?? row.allowedRoles ?? []
}

function setInherit(row: AccessMember, value: boolean) {
  draft.value[String(row.accountId)] = value ? null : [...(row.allowedRoles ?? [])]
}

function toggle(row: AccessMember, role: string, checked: boolean) {
  const values = selected(row)
  draft.value[String(row.accountId)] = checked ? [...values, role] : values.filter(value => value !== role)
}

async function save(row: AccessMember) {
  const id = String(row.accountId)
  saving.value = id
  error.value = ''
  try {
    await api.json('/project-members/{accountId}/roles', {
      method: 'PUT', params: { accountId: id }, headers: { 'X-Project-Id': selectedProject.value },
      body: { projectRoles: draft.value[id] },
    })
    ElMessage.success(t('工程岗位已保存', 'Project roles saved'))
    await auth.restore(true)
    if (auth.session) await load()
  } catch (failure) { error.value = r1Error(failure, t) }
  finally { saving.value = '' }
}

async function switchProject(id: string) {
  if (String(id) === selectedProject.value) return
  try { await auth.switchContext({ projectId: String(id) }) }
  catch (failure) { error.value = r1Error(failure, t) }
}
</script>

<template>
  <ElCard shadow="never" class="case-stack" data-testid="p28-matrix">
    <div class="case-row p28-matrix-heading">
      <h2>{{ t('工程 × 岗位授权矩阵', 'Project role matrix') }}</h2>
      <ElSelect :model-value="selectedProject" :aria-label="t('工程', 'Project')" style="max-width: 270px" @change="switchProject">
        <ElOption v-for="entry in project.projects" :key="String(entry.projectId)" :value="String(entry.projectId)"
          :label="t(entry.name, entry.nameEn)" />
      </ElSelect>
    </div>
    <ElAlert :title="t('业务运行员与独立签发人互斥。显式岗位须属于账号可用岗位。', 'Operator and authorizer are mutually exclusive. Only account roles can be assigned.')"
      type="info" show-icon :closable="false" />
    <ElAlert v-if="error" :title="error" type="error" :closable="false" />
    <ElTable v-loading="pending" :data="members" row-key="accountId" size="small"
      :empty-text="t('本工程暂无成员。', 'No members in this project.')">
      <ElTableColumn :label="t('工程成员', 'Project member')" min-width="145">
        <template #default="{ row }"><strong>{{ row.displayName }}</strong><br><small>{{ row.username }}</small></template>
      </ElTableColumn>
      <ElTableColumn :label="t('继承账号岗位', 'Inherit account roles')" min-width="110" align="center">
        <template #default="{ row }">
          <ElSwitch :model-value="draft[String(row.accountId)] === null" :disabled="!!saving"
            :aria-label="t('继承账号岗位', 'Inherit account roles')" :data-testid="'p28-inherit-' + String(row.accountId)"
            @change="(value: unknown) => setInherit(row, value === true)" />
        </template>
      </ElTableColumn>
      <ElTableColumn v-for="role in roles" :key="role" :label="roleName(role, t)" min-width="91" align="center">
        <template #default="{ row }">
          <ElTooltip :disabled="!conflictsWith(role, selected(row))" :content="t('职责分离 · 两项岗位互斥', 'Separation of duties · mutually exclusive roles')">
            <span><ElCheckbox :model-value="selected(row).includes(role)"
              :disabled="!!saving || draft[String(row.accountId)] === null || !row.allowedRoles?.includes(role) || conflictsWith(role, selected(row))"
              :aria-label="roleName(role, t)" :data-testid="'p28-role-' + String(row.accountId) + '-' + role"
              @change="(value: unknown) => toggle(row, role, value === true)" /></span>
          </ElTooltip>
        </template>
      </ElTableColumn>
      <ElTableColumn :label="t('操作', 'Actions')" min-width="90">
        <template #default="{ row }">
          <ElButton link type="primary" :loading="saving === String(row.accountId)"
            :disabled="!!saving || draft[String(row.accountId)]?.length === 0"
            :data-testid="'p28-matrix-save-' + String(row.accountId)" @click="save(row)">{{ t('保存', 'Save') }}</ElButton>
        </template>
      </ElTableColumn>
    </ElTable>
  </ElCard>
</template>

<style scoped>
.p28-matrix-heading { justify-content: space-between; margin-bottom: 12px; }
.el-alert { margin-bottom: 10px; }
</style>
