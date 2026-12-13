<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { ElMessage, type MenuInstance } from 'element-plus'
import { Antenna, Box, ChartNoAxesColumn, ChevronDown, CircleHelp, Crosshair, Database, Layers3, KeyRound, LogOut, PanelLeft, ShieldCheck } from 'lucide-vue-next'
import { useWorkbench } from '../workbench/context'
import type { Role } from '../stores/auth'
import { domains, routes } from '../router/routes'
import { zhCN } from '../locales/zh-CN'
import { enUS } from '../locales/en-US'
import PageCompactHeader from '../components/PageCompactHeader.vue'
import UserPreferences from './UserPreferences.vue'
import MonitoringBell from './MonitoringBell.vue'
import { r1Error } from '../api/r1Errors'

const { api, auth, locale, project, t } = useWorkbench()
const route = useRoute()
const router = useRouter()
const copy = computed(() => locale.value === 'zh-CN' ? zhCN : enUS)
const preferredCollapsed = ref(window.matchMedia('(max-width: 850px)').matches)
const collapsed = ref(false)
const groups = computed(() => domains.map(group => ({ ...group, items: routes.filter(item =>
  item.domain === group.id && (!item.requiresIotDirectory || auth.session?.iotDirectoryAvailable)),
})))
const icons = { project: Layers3, data: Database, iot: Antenna, analysis: ChartNoAxesColumn,
  scene: Box, duty: ShieldCheck, ops: Crosshair }
const activePath = computed(() => routes.some(item => item.path === route.path) ? route.path : '')
const activeGroup = computed(() => String(route.meta.domain ?? 'project'))
const navigation = ref<MenuInstance>()
const role = computed(() => auth.session?.role)
const roleOrder: readonly Role[] = ['project_admin', 'iot_engineer', 'operator', 'authorizer', 'viewer']
const grants = computed(() => roleOrder.filter(item => auth.session?.allowedRoles.includes(item)))
const siteLabel = computed(() => `${copy.value[project.site]} · ${project.site === 'vehicle'
  ? t('离线自治', 'Offline autonomy') : t('在线服务', 'Online service')}`)
const projectOptions = computed(() => {
  const names = project.projects.map(item => ({ id: String(item.projectId), name: t(item.name, item.nameEn) }))
  const countByName = new Map<string, number>()
  for (const { name } of names) countByName.set(name, (countByName.get(name) ?? 0) + 1)
  return names.map(({ id, name }) => ({ id, label: (countByName.get(name) ?? 0) > 1 ? name + ' · ' + id : name }))
})

watch(() => route.path, () => {
  collapsed.value = Boolean(route.meta.spatial) || preferredCollapsed.value
}, { immediate: true })

watch([activeGroup, collapsed], async ([group, isCollapsed]) => {
  if (isCollapsed || !group) return
  await nextTick()
  if (collapsed.value) return
  try { navigation.value?.open(group) }
  catch { /* 折叠态过渡期间子菜单尚未完成注册时，由 default-openeds 维持展开 */ }
}, { flush: 'post' })

function toggleNavigation() {
  collapsed.value = !collapsed.value
  if (!route.meta.spatial) preferredCollapsed.value = collapsed.value
}

async function switchProject(projectId: string) {
  if (projectId === project.currentProjectId) return
  try { await auth.switchContext({ projectId }) }
  catch { ElMessage.error(copy.value.contextFailed) }
}

async function switchRole(value: Role) {
  if (auth.busy || value === role.value || !grants.value.includes(value)) return
  try {
    await auth.switchContext({ role: value })
    await nextTick()
    document.getElementById(`is3-role-${value}`)?.focus()
  } catch { ElMessage.error(copy.value.contextFailed) }
}

const passwordOpen = ref(false)
const passwordSaving = ref(false)
const passwordError = ref('')
const passwordForm = ref({ currentPassword: '', newPassword: '', confirm: '' })

function openPassword() {
  passwordForm.value = { currentPassword: '', newPassword: '', confirm: '' }
  passwordError.value = ''
  passwordOpen.value = true
}

async function changePassword() {
  const { currentPassword, newPassword, confirm } = passwordForm.value
  if (newPassword !== confirm || passwordSaving.value) return
  passwordSaving.value = true
  passwordError.value = ''
  try {
    await api.json('/auth/password', { method: 'POST', body: { currentPassword, newPassword } })
    passwordOpen.value = false
    await auth.restore(true)
    await router.replace({ name: 'login' })
    ElMessage.success(t('密码已更新，请重新登录。', 'Password updated. Sign in again.'))
  } catch (failure) { passwordError.value = r1Error(failure, t) }
  finally { passwordSaving.value = false }
}

async function signOut() {
  try {
    await auth.logout()
    await router.replace({ name: 'login' })
  } catch { ElMessage.error(copy.value.logoutFailed) }
}
</script>

<template>
  <ElContainer class="is3-shell" direction="vertical" :class="{ 'rail-closed': collapsed }">
    <ElHeader height="48px" class="shell-topbar">
      <ElButton class="rail-toggle" size="small" :aria-expanded="!collapsed" aria-controls="workspace-navigation"
        :aria-label="collapsed ? copy.expand : copy.collapse" data-testid="navigation-toggle" @click="toggleNavigation">
        <PanelLeft :size="16" />
      </ElButton>
      <RouterLink class="shell-brand" to="/" :aria-label="copy.platform">
        <span class="is3-brand-mark">iS3</span>
        <strong>{{ copy.brand }}</strong>
      </RouterLink>
      <span class="shell-university">{{ copy.university }}</span>
      <ElSelect :model-value="project.currentProjectId" class="current-project-select" size="small"
        :aria-label="copy.project" :loading="project.projectsLoading" :disabled="auth.busy || !project.projects.length"
        data-testid="current-project" @change="switchProject">
        <template #label="{ label }"><span class="project-label">{{ copy.project }}</span>{{ label || project.projectName }}</template>
        <ElOption v-for="item in projectOptions" :key="item.id" :value="item.id" :label="item.label" :title="item.label" />
      </ElSelect>
      <ElTag round type="success" effect="plain" class="site-status" :title="siteLabel" data-testid="site-status">
        <span class="status-dot" aria-hidden="true"></span><span class="site-label">{{ siteLabel }}</span>
      </ElTag>
      <MonitoringBell />
      <ElDropdown trigger="click" :hide-on-click="false" placement="bottom-end" class="user-dropdown">
        <ElButton round size="small" class="user-trigger" :aria-label="copy.profile" data-testid="user-menu">
          <ElAvatar :size="24">{{ Array.from(auth.session?.displayName ?? '').at(0) }}</ElAvatar>
          <strong>{{ auth.session?.displayName }}</strong>
          <ChevronDown :size="13" aria-hidden="true" />
        </ElButton>
        <template #dropdown>
          <section class="is3-profile-panel" :aria-label="copy.profile">
            <div class="profile-identity">
              <ElAvatar :size="35">{{ Array.from(auth.session?.displayName ?? '').at(0) }}</ElAvatar>
              <div>
                <strong>{{ auth.session?.displayName }}</strong>
                <small>{{ auth.session?.username }}</small>
                <small>{{ auth.session?.orgUnit }}</small>
              </div>
            </div>
            <UserPreferences />
            <ElButton class="profile-signout" data-testid="change-password" @click="openPassword">
              <KeyRound :size="15" />{{ t('修改密码', 'Change password') }}
            </ElButton>
            <ElButton class="profile-signout" :loading="auth.busy" data-testid="logout" @click="signOut">
              <LogOut :size="15" />{{ copy.logout }}
            </ElButton>
          </section>
        </template>
      </ElDropdown>
      <ElTooltip :content="copy.helpTooltip" placement="bottom-end">
        <ElButton tag="a" href="/help/index.html" target="_blank" rel="noopener noreferrer" round size="small"
          class="help-trigger" :aria-label="`${copy.help}：${copy.helpTooltip}`" data-testid="topbar-help">
          <CircleHelp :size="15" aria-hidden="true" />
          <span class="help-label">{{ copy.help }}</span>
        </ElButton>
      </ElTooltip>
    </ElHeader>

    <section v-if="role && grants.length" class="shell-rolebar" data-testid="workspace-rolebar" :aria-label="copy.role">
      <div class="rolebar-primary">
        <span class="rolebar-label">{{ t('当前岗位', 'Current role') }}</span>
        <div v-if="grants.length > 1" class="rolebar-options" role="group" :aria-label="copy.switchRole"
          :aria-busy="auth.busy" data-testid="authorized-role">
          <button v-for="item in grants" :id="`is3-role-${item}`" :key="item" type="button" class="role-option"
            :aria-pressed="item === role" :disabled="auth.busy"
            :data-testid="item === role ? 'active-role' : `workspace-role-${item}`"
            :data-role="item" @click="switchRole(item)">
            {{ copy[item] }}
          </button>
        </div>
        <span v-else class="role-option role-current" data-testid="active-role" :data-role="role">{{ copy[role] }}</span>
      </div>
    </section>

    <ElContainer class="shell-below">
      <ElAside id="workspace-navigation" class="shell-rail" :width="collapsed ? '54px' : '212px'" :aria-label="copy.navigation">
        <ElMenu ref="navigation" class="shell-nav" :collapse="collapsed" :collapse-transition="false"
          :default-active="activePath" :default-openeds="[activeGroup]" router>
          <ElSubMenu v-for="group in groups" :key="group.id" :index="group.id" :class="{ 'system-group': group.id === 'ops' }"
            :popper-class="`is3-nav-popper nav-${group.id}`" :aria-label="t(group.zh, group.en)">
            <template #title>
              <ElIcon :size="16"><component :is="icons[group.id]" /></ElIcon>
              <span class="nav-group-label" :title="t(group.zh, group.en)">{{ t(group.navZh, group.navEn) }}</span>
            </template>
            <ElMenuItem v-for="item in group.items" :key="item.path" :index="item.path"
              :aria-current="item.path === route.path ? 'page' : undefined" :title="t(item.zh, item.en)">
              <span class="nav-item-label">{{ t(item.navZh, item.navEn) }}</span>
            </ElMenuItem>
          </ElSubMenu>
        </ElMenu>
      </ElAside>

      <ElMain class="shell-main" :class="{ 'spatial-main': route.meta.spatial }" :aria-label="copy.main">
        <PageCompactHeader />
        <ElAlert v-if="project.projectsFailed" type="warning" show-icon :closable="false" :title="copy.projectUnavailable">
          <ElButton link @click="project.loadProjects">{{ copy.retry }}</ElButton>
        </ElAlert>
        <div class="shell-page">
          <RouterView v-if="project.setupReady" :key="`${auth.session?.accountId}:${project.currentProjectId}`" />
        </div>
      </ElMain>
    </ElContainer>
    <ElDialog v-model="passwordOpen" :title="t('修改密码', 'Change password')" width="min(425px, 94vw)"
      append-to-body @closed="passwordForm = { currentPassword: '', newPassword: '', confirm: '' }">
      <ElAlert v-if="passwordError" type="error" :title="passwordError" :closable="false" />
      <ElForm label-position="top" @submit.prevent="changePassword">
        <ElFormItem :label="t('当前密码', 'Current password')" required>
          <ElInput v-model="passwordForm.currentPassword" type="password" autocomplete="current-password" show-password data-testid="current-password" />
        </ElFormItem>
        <ElFormItem :label="t('新密码', 'New password')" required>
          <ElInput v-model="passwordForm.newPassword" type="password" autocomplete="new-password" show-password data-testid="new-password" />
        </ElFormItem>
        <ElFormItem :label="t('确认新密码', 'Confirm new password')" required
          :error="passwordForm.confirm && passwordForm.newPassword !== passwordForm.confirm ? t('两次密码不一致', 'Passwords do not match') : ''">
          <ElInput v-model="passwordForm.confirm" type="password" autocomplete="new-password" show-password data-testid="confirm-password" />
        </ElFormItem>
      </ElForm>
      <template #footer>
        <ElButton @click="passwordOpen = false">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :loading="passwordSaving" :disabled="!passwordForm.currentPassword || !passwordForm.newPassword
          || passwordForm.confirm !== passwordForm.newPassword" data-testid="submit-password-change" @click="changePassword">{{ t('保存密码', 'Save password') }}</ElButton>
      </template>
    </ElDialog>
  </ElContainer>
</template>

<style scoped>
.is3-shell { height: 100dvh; min-height: 0; min-width: 305px; overflow: hidden; }
.shell-topbar { display: flex; align-items: center; gap: 10px; padding: 0 13px; flex-shrink: 0;
  background: var(--panel); border-bottom: 1px solid var(--line); z-index: 5; }
.rail-toggle { width: 31px; height: 29px; padding-inline: 0; flex: 0 0 auto; }
.shell-brand { display: flex; align-items: center; gap: 7px; flex: 0 0 auto; color: var(--text); text-decoration: none; white-space: nowrap; }
.shell-brand strong { font-size: 14px; font-weight: 600; }
.shell-university { padding-inline-start: 9px; border-inline-start: 1px solid var(--line); color: var(--muted); white-space: nowrap; }
.current-project-select { width: min(32vw, 280px); flex-shrink: 1; min-width: 115px; }
.project-label { color: var(--muted); margin-inline-end: 7px; }
.shell-topbar > .site-status { margin-inline-start: auto; }
.status-dot { display: inline-block; width: 7px; height: 7px; border-radius: 50%; background: currentColor; margin-inline-end: 5px; }
.shell-rolebar {
  display: grid; gap: 4px; min-width: 0; padding: 5px 13px; flex: none;
  background: var(--panel-raised); border-bottom: 1px solid var(--line);
}
.rolebar-primary { display: flex; align-items: flex-start; flex-wrap: wrap; gap: 4px 10px; min-width: 0; }
.rolebar-label { flex: none; padding-block: 4px; font-size: var(--type-meta); color: var(--muted); }
.rolebar-options { display: flex; flex-wrap: wrap; gap: 4px 6px; min-width: 0; }
.role-option {
  display: inline-flex; align-items: center; min-width: 0; min-height: 26px; padding: 3px 9px;
  border: 1px solid var(--line); border-radius: 6px; background: var(--panel); color: var(--text);
  font: 600 var(--type-meta)/1.3 var(--font); overflow-wrap: anywhere;
}
button.role-option:hover { border-color: var(--accent); color: var(--accent); }
.role-option[aria-pressed='true'], .role-current {
  color: var(--accent); background: var(--accent-soft); border-color: var(--accent); cursor: default;
}
.role-option:disabled {
  color: var(--disabled-text); background: var(--disabled-bg); border-color: var(--line); cursor: wait;
}
.role-option:focus-visible { outline: 2px solid var(--focus); outline-offset: 1px; }
.user-dropdown { flex: 0 0 auto; }
.user-trigger { padding: 2px 7px 2px 3px; min-height: 31px; }
.user-trigger :deep(> span) { gap: 5px; }
.user-trigger strong { max-inline-size: 12vw; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.help-trigger { flex: 0 0 auto; min-height: 31px; padding: 2px 10px; margin: 0; text-decoration: none; }
.help-trigger :deep(> span) { display: inline-flex; align-items: center; gap: 5px; }
.profile-identity { display: flex; align-items: center; gap: 9px; margin-bottom: 8px; }
.profile-identity small { display: block; color: var(--muted); }
.profile-signout { width: 100%; }
.profile-signout :deep(> span) { gap: 6px; }
.shell-below { flex: 1 1 0; min-height: 0; overflow: hidden; }
.shell-rail {
  flex: 0 0 auto; min-height: 0; background: var(--panel); border-inline-end: 1px solid var(--line);
  overflow: hidden auto; overscroll-behavior-y: contain; scrollbar-width: thin;
  scrollbar-color: var(--line) transparent;
}
.shell-nav { display: flex; flex-direction: column; min-height: 100%; gap: 3px; border: 0; padding: 5px 6px 8px; }
.shell-nav :deep(.el-sub-menu) { flex: 0 0 auto; }
.shell-nav :deep(.el-sub-menu__title) {
  border-radius: 6px; gap: 8px; padding-inline: 8px 20px; color: var(--text);
  font-size: 13px; font-weight: 650;
}
.shell-nav :deep(.el-sub-menu__title .el-icon) { margin: 0; min-width: 16px; }
.shell-nav :deep(.el-sub-menu__title .el-sub-menu__icon-arrow) { inset-inline-end: 5px; inset-inline-start: auto; }
.nav-group-label, .nav-item-label { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.shell-nav :deep(.el-sub-menu.is-active > .el-sub-menu__title) { color: var(--accent); background: var(--panel-raised); }
.shell-nav :deep(.el-menu--inline) {
  margin: 1px 0 4px 24px; padding-inline-start: 16px;
  border-inline-start: 1px solid var(--line); background: transparent;
}
.shell-nav :deep(.el-menu--inline .el-menu-item) {
  min-width: 0; border-radius: 5px; padding-inline-end: 7px;
  color: var(--muted); font-size: 12px; font-weight: 500;
}
.shell-nav :deep(.el-menu--inline .el-menu-item:hover) { color: var(--text); background: var(--panel-raised); }
.shell-nav :deep(.el-menu--inline .el-menu-item.is-active) {
  color: var(--accent); background: var(--accent-soft); box-shadow: inset 2px 0 var(--accent); font-weight: 650;
}
.shell-nav :deep(:is(.el-menu-item, .el-sub-menu__title):focus-visible) {
  outline: 2px solid var(--focus); outline-offset: -2px;
}
.shell-nav :deep(.system-group) { margin-top: auto; padding-top: 5px; border-top: 1px solid var(--line); }
.rail-closed .shell-rail { scrollbar-width: none; }
.rail-closed .shell-nav { width: 53px; }
.rail-closed .shell-nav :deep(> .el-sub-menu > .el-sub-menu__title) { padding: 0 10px; justify-content: center; gap: 0; }
.rail-closed .shell-nav :deep(> .el-sub-menu > .el-sub-menu__title > i) { height: auto; width: auto; visibility: visible; }
.shell-main {
  display: flex; flex-direction: column; gap: 12px; min-width: 0; min-height: 0; padding: 12px 16px 22px;
  overflow: auto; overscroll-behavior-y: contain;
}
.shell-page { min-width: 0; }
.shell-page:has(> .blueprint-view > .assistant-panel) {
  display: grid; grid-template: minmax(0, 1fr) / minmax(0, 1fr); flex: 1; min-height: 0;
}
@media(min-width:901px){.shell-page:has(> .asset-workspace){flex:1; min-height:0;}}
.spatial-main { padding: 8px; }
.spatial-main .shell-page { position: relative; flex: 1; min-height: 0; }
@media (max-width: 1080px) { .shell-university { display: none; } }
@media (max-width: 800px) {
  .shell-brand strong, .project-label, .user-trigger strong, .help-label { display: none; }
  .help-trigger { padding: 2px 7px; }
  .shell-topbar { gap: 6px; padding-inline: 6px; }
  .current-project-select { width: 100%; min-width: 90px; }
  .shell-rolebar { padding-inline: 6px; }
  .rolebar-primary { gap: 4px 6px; }
  .role-option { min-height: 28px; padding-inline: 7px; }
  .shell-main { padding-inline: 6px; }
}
@media (max-width: 540px) {
  .site-status { padding-inline: 5px; }
  .status-dot { margin-inline-end: 0; }
  .site-label { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
}
</style>
