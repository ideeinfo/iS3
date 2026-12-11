<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Building2, KeyRound, LockKeyhole, ShieldCheck, Users } from 'lucide-vue-next'
import { r1Error } from '../../api/r1Errors'
import { useWorkbench } from '../../workbench/context'
import ProjectRoleMatrixPanel from '../../components/settings/ProjectRoleMatrixPanel.vue'
import ServiceTokenManagerPanel from '../../components/settings/ServiceTokenManagerPanel.vue'
import SsoOidcConfigPanel from '../../components/settings/SsoOidcConfigPanel.vue'
import { conflictsWith, humanRoles, roleName, type AccessOrganization, type AccessUser } from '../../components/settings/accessRoles'

const { api, auth, project, t, sessionKey } = useWorkbench()
const isAdmin = computed(() => auth.session?.isPlatformAdmin === true)
const allowed = computed(() => isAdmin.value || auth.session?.role === 'project_admin')
const tabKey = 'is3.access.tab.' + String(auth.session?.accountId ?? '')
const savedTab = sessionStorage.getItem(tabKey)
const tab = ref(savedTab === 'matrix' ? savedTab : isAdmin.value ? 'users' : 'matrix')
watch(tab, value => sessionStorage.setItem(tabKey, value))
const orgs = ref<AccessOrganization[]>([])
const users = ref<AccessUser[]>([])
const tokenUsers = ref<AccessUser[]>([])
const selection = ref('')
const status = ref('')
const query = ref('')
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const dialogError = ref('')
const revision = ref(0)
const tree = computed(() => {
  type Node = AccessOrganization & { children: Node[] }
  const byId = new Map<string, Node>(orgs.value.map(org => [String(org.orgId), { ...org, children: [] }]))
  const roots: Node[] = []
  for (const org of byId.values()) {
    const parent = org.parentOrgId ? byId.get(String(org.parentOrgId)) : undefined
    if (parent) parent.children.push(org)
    else roots.push(org)
  }
  return roots
})
const selectedOrg = computed(() => orgs.value.find(org => String(org.orgId) === String(selection.value)))

watch([sessionKey, revision], async (_, __, onCleanup) => {
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  if (!allowed.value) return
  try {
    orgs.value = (await api.json<{ items: AccessOrganization[] }>('/admin/orgs', { signal: controller.signal })).items
  } catch (failure) { if (!controller.signal.aborted) error.value = r1Error(failure, t) }
}, { immediate: true })

watch([sessionKey, revision, tab, selection, status, query], async (_, __, onCleanup) => {
  if (!isAdmin.value || !['users', 'tokens'].includes(tab.value)) return
  const controller = new AbortController()
  onCleanup(() => controller.abort())
  loading.value = true
  error.value = ''
  try {
    const tokenTab = tab.value === 'tokens'
    const data = await api.json<{ items: AccessUser[] }>('/admin/users', { signal: controller.signal,
      query: tokenTab ? undefined : { orgId: selection.value || undefined, status: status.value || undefined, q: query.value || undefined },
    })
    if (!controller.signal.aborted) {
      if (tokenTab) tokenUsers.value = data.items
      else users.value = data.items
    }
  } catch (failure) { if (!controller.signal.aborted) error.value = r1Error(failure, t) }
  finally { if (!controller.signal.aborted) loading.value = false }
}, { immediate: true })

watch(isAdmin, active => {
  if (!active && (tab.value === 'tokens' || tab.value === 'security')) tab.value = 'matrix'
})

const orgEditor = ref<{ orgId?: string; name: string; parentOrgId: string; code?: string; sortOrder: number }>()
function openOrg(existing?: AccessOrganization) {
  dialogError.value = ''
  orgEditor.value = existing ? { orgId: String(existing.orgId), name: existing.name, parentOrgId: existing.parentOrgId ?? '',
    sortOrder: existing.sortOrder } : { name: '', parentOrgId: selection.value, code: '', sortOrder: 0 }
}
async function saveOrg() {
  const item = orgEditor.value
  if (!item?.name || saving.value) return
  saving.value = true
  dialogError.value = ''
  try {
    const body = { name: item.name, parentOrgId: item.parentOrgId || null, sortOrder: item.sortOrder }
    if (item.orgId) await api.json('/admin/orgs/{orgId}', { method: 'PUT', params: { orgId: item.orgId }, body })
    else await api.json('/admin/orgs', { method: 'POST', body: { ...body, code: item.code || undefined } })
    orgEditor.value = undefined
    revision.value++
  } catch (failure) { dialogError.value = r1Error(failure, t) }
  finally { saving.value = false }
}

async function removeOrg(org: AccessOrganization) {
  try {
    await ElMessageBox.confirm(t('删除该组织？系统会检查下属组织和成员。', 'Delete this organization? Subunits and members will be checked.'),
      org.name, { type: 'warning', confirmButtonText: t('删除', 'Delete'), cancelButtonText: t('取消', 'Cancel') })
  } catch { return }
  try {
    await api.json('/admin/orgs/{orgId}', { method: 'DELETE', params: { orgId: String(org.orgId) } })
    selection.value = ''
    revision.value++
  } catch (failure) { error.value = r1Error(failure, t) }
}

const userEditor = ref<{ accountId?: string; username: string; displayName: string; email: string; orgId: string;
  principalType: string; defaultRole: string; allowedRoles: string[]; initialPassword: string; projectIds: string[]; isPlatformAdmin: boolean }>()
const options = computed(() => {
  switch (userEditor.value?.principalType) {
    case 'service': return ['adapter', 'worker']
    case 'agent': return ['config_assistant']
    default: return [...humanRoles]
  }
})
function openUser(user?: AccessUser) {
  dialogError.value = ''
  userEditor.value = {
    accountId: user?.accountId, username: user?.username ?? '', displayName: user?.displayName ?? '',
    email: user?.email ?? '', orgId: user?.orgId ?? selection.value, principalType: user?.principalType ?? 'human',
    defaultRole: user?.defaultRole ?? 'viewer', allowedRoles: user?.allowedRoles ? [...user.allowedRoles] : ['viewer'],
    initialPassword: '', projectIds: project.currentProjectId ? [String(project.currentProjectId)] : [],
    isPlatformAdmin: user?.isPlatformAdmin ?? false,
  }
}
function replaceRole(role: string) {
  const user = userEditor.value
  if (!user) return
  user.defaultRole = role
  user.allowedRoles = [role]
}
function principalChanged() {
  if (options.value[0]) replaceRole(userEditor.value?.principalType === 'human' ? 'viewer' : options.value[0])
}
function repairDefault() {
  const user = userEditor.value
  if (user && !user.allowedRoles.includes(user.defaultRole)) user.defaultRole = user.allowedRoles[0] ?? ''
}
async function saveUser() {
  const user = userEditor.value
  if (!user || saving.value) return
  saving.value = true
  dialogError.value = ''
  try {
    const { displayName, email, orgId, defaultRole, allowedRoles } = user
    const base = { displayName, email: email || null, orgId: orgId || null, defaultRole, allowedRoles }
    if (user.accountId) {
      await api.json('/admin/users/{accountId}', { method: 'PUT', params: { accountId: String(user.accountId) },
        body: { ...base, isPlatformAdmin: user.isPlatformAdmin },
      })
    } else {
      const { username, principalType, initialPassword, projectIds } = user
      await api.json('/admin/users', { method: 'POST', body: { ...base, username, principalType,
        initialPassword: principalType === 'human' ? initialPassword : undefined, projectIds },
      })
    }
    userEditor.value = undefined
    ElMessage.success(t('用户已保存', 'User saved'))
    revision.value++
    if (String(user.accountId) === String(auth.session?.accountId)) await auth.restore(true)
  } catch (failure) { dialogError.value = r1Error(failure, t) }
  finally { saving.value = false }
}

async function toggleStatus(user: AccessUser) {
  const next = user.status === 'active' ? 'disabled' : 'active'
  try {
    await ElMessageBox.confirm(next === 'disabled'
      ? t('停用后，该用户的会话和服务令牌立即失效。', 'Disabling invalidates the user’s sessions and service tokens.')
      : t('恢复该账号的登录权限？', 'Restore sign-in access for this account?'), user.displayName,
    { type: 'warning', confirmButtonText: t('确认', 'Confirm'), cancelButtonText: t('取消', 'Cancel') })
  } catch { return }
  try {
    await api.json('/admin/users/{accountId}/status', { method: 'POST', params: { accountId: String(user.accountId) },
      body: { status: next },
    })
    revision.value++
  } catch (failure) { error.value = r1Error(failure, t) }
}

const resetting = ref<AccessUser>()
const password = ref('')
function openReset(account: AccessUser) {
  dialogError.value = ''
  password.value = ''
  resetting.value = account
}
async function resetPassword() {
  if (!resetting.value || saving.value) return
  saving.value = true
  dialogError.value = ''
  try {
    await api.json('/admin/users/{accountId}/reset-password', { method: 'POST',
      params: { accountId: String(resetting.value.accountId) }, body: { newPassword: password.value },
    })
    if (String(resetting.value.accountId) === String(auth.session?.accountId)) await auth.restore(true)
    resetting.value = undefined
    ElMessage.success(t('密码已重置，旧会话已失效', 'Password reset. Previous sessions ended.'))
  } catch (failure) { dialogError.value = r1Error(failure, t) }
  finally { password.value = ''; saving.value = false }
}

function principalName(type: string) {
  if (type === 'service') return t('服务', 'Service')
  return type === 'agent' ? t('智能体', 'Agent') : t('人类用户', 'Human')
}
</script>

<template>
  <article class="case-page p28-page" data-testid="p28-page">
    <ElAlert v-if="!allowed" type="warning" :closable="false" :title="t('当前岗位无权管理用户与访问。', 'Your current role cannot manage users and access.')" />
    <template v-else>
      <Teleport defer to="#is3-page-actions">
        <ElButton v-if="isAdmin && tab === 'users'" type="primary" size="small" data-testid="p28-create-user" @click="openUser()">
          {{ t('+ 新建用户', '+ New user') }}
        </ElButton>
      </Teleport>
      <ElAlert v-if="error" :title="error" type="error" show-icon :closable="false" />
      <ElTabs v-model="tab" data-testid="p28-tabs">
        <ElTabPane name="users">
          <template #label><span class="p28-tab-label"><Users :size="16" />{{ t('组织与用户', 'Organizations & users') }}</span></template>
          <div v-if="tab === 'users'" class="p28-user-layout">
            <ElCard shadow="never" class="p28-org-tree">
              <template #header><div class="case-row p28-heading"><h2><Building2 :size="16" />{{ t('组织部门', 'Organizations') }}</h2>
                <ElButton v-if="isAdmin" link type="primary" data-testid="p28-create-org" @click="openOrg()">{{ t('新建', 'New') }}</ElButton>
              </div></template>
              <ElButton link :type="selection ? 'default' : 'primary'" @click="selection = ''">{{ t('全部组织', 'All organizations') }}</ElButton>
              <ElTree :data="tree" node-key="orgId" :props="{ label: 'name' }" :expand-on-click-node="false" default-expand-all
                highlight-current :current-node-key="selection || undefined" @node-click="(item: AccessOrganization) => selection = String(item.orgId)">
                <template #default="{ data }"><span class="p28-tree-name">{{ data.name }}</span><ElTag round size="small" type="info">{{ data.memberCount }}</ElTag></template>
              </ElTree>
              <div v-if="isAdmin && selectedOrg" class="case-row p28-org-actions">
                <ElButton link type="primary" data-testid="p28-org-edit" @click="openOrg(selectedOrg)">{{ t('编辑部门', 'Edit organization') }}</ElButton>
                <ElButton link type="danger" data-testid="p28-org-delete" @click="removeOrg(selectedOrg)">{{ t('删除部门', 'Delete organization') }}</ElButton>
              </div>
            </ElCard>
            <ElCard v-if="isAdmin" shadow="never">
              <template #header><div class="case-row p28-heading"><h2>{{ t('用户账号', 'User accounts') }}</h2></div></template>
              <div class="case-row p28-filter">
                <ElInput v-model.trim="query" clearable :aria-label="t('搜索用户', 'Search users')"
                  :placeholder="t('搜索姓名、登录名或邮箱', 'Search name, username or email')" data-testid="p28-user-search" />
                <ElSelect v-model="status" :aria-label="t('筛选状态', 'Filter by status')">
                  <ElOption value="" :label="t('全部状态', 'All statuses')" />
                  <ElOption value="active" :label="t('启用', 'Active')" />
                  <ElOption value="disabled" :label="t('停用', 'Disabled')" />
                </ElSelect>
              </div>
              <ElTable v-loading="loading" :data="users" row-key="accountId" size="small" :empty-text="t('没有符合条件的用户。', 'No matching users.')">
                <ElTableColumn :label="t('用户', 'User')" min-width="150">
                  <template #default="{ row }"><strong>{{ row.displayName }}</strong><br><small>{{ row.username }}</small></template>
                </ElTableColumn>
                <ElTableColumn prop="orgName" :label="t('组织部门', 'Organization')" min-width="120" show-overflow-tooltip />
                <ElTableColumn :label="t('默认岗位', 'Default role')" min-width="133">
                  <template #default="{ row }"><ElTag size="small" effect="plain">{{ roleName(row.defaultRole, t) }}</ElTag>
                    <ElTag v-if="row.isPlatformAdmin" size="small" type="warning" effect="plain">{{ t('平台管理员', 'Platform administrator') }}</ElTag></template>
                </ElTableColumn>
                <ElTableColumn :label="t('状态', 'Status')" min-width="72">
                  <template #default="{ row }"><ElTag size="small" :type="row.status === 'active' ? 'success' : 'info'">{{ row.status === 'active' ? t('启用', 'Active') : t('停用', 'Disabled') }}</ElTag></template>
                </ElTableColumn>
                <ElTableColumn prop="projectCount" :label="t('工程数', 'Projects')" min-width="65" align="center" />
                <ElTableColumn :label="t('操作', 'Actions')" min-width="170">
                  <template #default="{ row }">
                    <ElButton link type="primary" :data-testid="'p28-user-edit-' + String(row.accountId)" @click="openUser(row)">{{ t('编辑', 'Edit') }}</ElButton>
                    <ElButton v-if="row.principalType === 'human'" link :data-testid="'p28-user-reset-' + String(row.accountId)" @click="openReset(row)">{{ t('重置密码', 'Reset password') }}</ElButton>
                    <ElButton link :type="row.status === 'active' ? 'danger' : 'success'" :disabled="String(row.accountId) === String(auth.session?.accountId)"
                      :data-testid="'p28-user-status-' + String(row.accountId)" @click="toggleStatus(row)">{{ row.status === 'active' ? t('停用', 'Disable') : t('启用', 'Enable') }}</ElButton>
                  </template>
                </ElTableColumn>
              </ElTable>
            </ElCard>
            <ElAlert v-else type="info" show-icon :closable="false" :title="t('工程管理员可查看组织与维护当前工程岗位。', 'Project administrators can view organizations and manage roles for the current project.')" />
          </div>
        </ElTabPane>
        <ElTabPane name="matrix">
          <template #label><span class="p28-tab-label"><ShieldCheck :size="16" />{{ t('工程岗位矩阵', 'Project role matrix') }}</span></template>
          <ProjectRoleMatrixPanel v-if="tab === 'matrix'" />
        </ElTabPane>
        <ElTabPane v-if="isAdmin" name="tokens">
          <template #label><span class="p28-tab-label"><KeyRound :size="16" />{{ t('服务令牌', 'Service tokens') }}</span></template>
          <ServiceTokenManagerPanel v-if="tab === 'tokens'" :users="tokenUsers" />
        </ElTabPane>
        <ElTabPane v-if="isAdmin" name="security">
          <template #label><span class="p28-tab-label"><LockKeyhole :size="16" />{{ t('单点登录与安全', 'Single sign-on & security') }}</span></template>
          <SsoOidcConfigPanel v-if="tab === 'security'" />
        </ElTabPane>
      </ElTabs>
    </template>

    <ElDialog :model-value="!!orgEditor" :title="orgEditor?.orgId ? t('编辑组织', 'Edit organization') : t('新建组织', 'New organization')"
      width="min(465px, 94vw)" @update:model-value="(open: boolean) => { if (!open) orgEditor = undefined }">
      <ElAlert v-if="dialogError" type="error" :title="dialogError" :closable="false" />
      <ElForm v-if="orgEditor" label-position="top" @submit.prevent="saveOrg">
        <ElFormItem :label="t('组织名称', 'Organization name')" required><ElInput v-model.trim="orgEditor.name" data-testid="p28-org-name" /></ElFormItem>
        <ElFormItem :label="t('上级组织', 'Parent organization')"><ElSelect v-model="orgEditor.parentOrgId" clearable filterable>
          <ElOption v-for="org in orgs.filter(o => String(o.orgId) !== String(orgEditor?.orgId))"
            :key="String(org.orgId)" :value="String(org.orgId)" :label="org.name" />
        </ElSelect></ElFormItem>
        <ElFormItem v-if="!orgEditor.orgId" :label="t('组织代码', 'Organization code')"><ElInput v-model.trim="orgEditor.code" /></ElFormItem>
        <ElFormItem :label="t('排序值', 'Sort order')"><ElInputNumber v-model="orgEditor.sortOrder" :precision="0" /></ElFormItem>
      </ElForm>
      <template #footer><ElButton @click="orgEditor = undefined">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :disabled="!orgEditor?.name" :loading="saving" data-testid="p28-org-save" @click="saveOrg">{{ t('保存', 'Save') }}</ElButton></template>
    </ElDialog>

    <ElDialog :model-value="!!userEditor" :title="userEditor?.accountId ? t('编辑用户', 'Edit user') : t('新建用户', 'New user')"
      width="min(585px, 94vw)" @update:model-value="(open: boolean) => { if (!open) userEditor = undefined }">
      <ElAlert v-if="dialogError" type="error" :title="dialogError" :closable="false" />
      <ElForm v-if="userEditor" label-position="top" class="p28-form-grid" @submit.prevent="saveUser">
        <ElFormItem :label="t('登录名', 'Username')" required><ElInput v-model.trim="userEditor.username" :readonly="!!userEditor.accountId" data-testid="p28-username" /></ElFormItem>
        <ElFormItem :label="t('显示名称', 'Display name')" required><ElInput v-model.trim="userEditor.displayName" data-testid="p28-display-name" /></ElFormItem>
        <ElFormItem :label="t('邮箱', 'Email')"><ElInput v-model.trim="userEditor.email" type="email" /></ElFormItem>
        <ElFormItem :label="t('组织部门', 'Organization')"><ElSelect v-model="userEditor.orgId" clearable filterable>
          <ElOption v-for="org in orgs" :key="String(org.orgId)" :value="String(org.orgId)" :label="org.name" />
        </ElSelect></ElFormItem>
        <ElFormItem :label="t('账号类型', 'Account type')" required>
          <ElSelect v-model="userEditor.principalType" :disabled="!!userEditor.accountId" @change="principalChanged">
            <ElOption v-for="type in ['human', 'service', 'agent']" :key="type" :value="type" :label="principalName(type)" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem :label="t('默认岗位', 'Default role')" required>
          <ElSelect v-if="userEditor.principalType === 'human'" v-model="userEditor.defaultRole">
            <ElOption v-for="role in userEditor.allowedRoles" :key="role" :value="role" :label="roleName(role, t)" />
          </ElSelect>
          <ElSelect v-else :model-value="userEditor.defaultRole" @change="replaceRole">
            <ElOption v-for="role in options" :key="role" :value="role" :label="roleName(role, t)" />
          </ElSelect>
        </ElFormItem>
        <ElFormItem v-if="userEditor.principalType === 'human'" :label="t('可用岗位', 'Account roles')" class="p28-full">
          <ElCheckboxGroup v-model="userEditor.allowedRoles" @change="repairDefault">
            <ElCheckbox v-for="role in options" :key="role" :value="role" :label="roleName(role, t)"
              :disabled="conflictsWith(role, userEditor.allowedRoles)" :data-testid="'p28-account-role-' + role" />
          </ElCheckboxGroup>
          <small>{{ t('业务运行员与独立签发人互斥。', 'Operator and authorizer are mutually exclusive.') }}</small>
        </ElFormItem>
        <ElFormItem v-if="!userEditor.accountId && userEditor.principalType === 'human'" :label="t('初始密码', 'Initial password')" required>
          <ElInput v-model="userEditor.initialPassword" type="password" autocomplete="new-password" show-password data-testid="p28-initial-password" />
        </ElFormItem>
        <ElFormItem v-if="!userEditor.accountId" :label="t('分配工程', 'Assign projects')">
          <ElSelect v-model="userEditor.projectIds" multiple filterable><ElOption v-for="item in project.projects"
            :key="String(item.projectId)" :value="String(item.projectId)" :label="t(item.name, item.nameEn)" /></ElSelect>
        </ElFormItem>
        <ElFormItem v-if="userEditor.accountId && userEditor.principalType === 'human'" :label="t('平台管理员', 'Platform administrator')">
          <ElSwitch v-model="userEditor.isPlatformAdmin" />
        </ElFormItem>
      </ElForm>
      <template #footer><ElButton @click="userEditor = undefined">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :disabled="!userEditor?.username || !userEditor?.displayName || !userEditor?.defaultRole
          || (!userEditor.accountId && userEditor.principalType === 'human' && !userEditor.initialPassword)" :loading="saving"
          data-testid="p28-user-save" @click="saveUser">{{ t('保存', 'Save') }}</ElButton></template>
    </ElDialog>

    <ElDialog :model-value="!!resetting" :title="t('重置用户密码', 'Reset user password')"
      width="min(440px, 94vw)" @update:model-value="(open: boolean) => { if (!open) { resetting = undefined; password = '' } }">
      <ElAlert v-if="dialogError" type="error" :title="dialogError" :closable="false" />
      <ElForm label-position="top" @submit.prevent="resetPassword">
        <ElFormItem :label="t('新密码', 'New password')" required>
          <ElInput v-model="password" type="password" autocomplete="new-password" show-password data-testid="p28-reset-password" />
        </ElFormItem>
      </ElForm>
      <template #footer><ElButton @click="resetting = undefined; password = ''">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :disabled="!password" :loading="saving" data-testid="p28-reset-save" @click="resetPassword">{{ t('重置密码', 'Reset password') }}</ElButton></template>
    </ElDialog>
  </article>
</template>

<style scoped>
.p28-user-layout { display: grid; grid-template-columns: minmax(218px, 1fr) minmax(0, 3.5fr); gap: 12px; align-items: start; }
.p28-tab-label, .p28-heading h2 { display: inline-flex; gap: 6px; align-items: center; }
.p28-heading { justify-content: space-between; }
.p28-tree-name { font-size: 13px; flex: 1; overflow: hidden; text-overflow: ellipsis; padding-right: 6px; }
.p28-org-actions { margin-top: 8px; }
.p28-filter { display: grid; grid-template-columns: minmax(140px, 270px) minmax(110px, 150px); margin-bottom: 12px; }
.p28-form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 0 12px; }
.p28-full { grid-column: 1 / -1; }
.el-alert { margin-bottom: 8px; }
@media (max-width: 850px) { .p28-user-layout { grid-template-columns: 1fr; } }
@media (max-width: 480px) { .p28-form-grid { grid-template-columns: 1fr; } }
</style>
