<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElAlert, ElButton, ElMessage } from 'element-plus'
import { useAuthStore, type Role } from '../stores/auth'
import { useWorkspaceStore } from '../stores/workspace'

const props = withDefaults(defineProps<{
  requiredRoles: Role[]
  actionLabelZh?: string
  actionLabelEn?: string
  dualAuthNoticeZh?: string
  dualAuthNoticeEn?: string
}>(), {
  actionLabelZh: '当前页面的新建、导入或提交操作',
  actionLabelEn: 'create, import, or submit actions on this page',
  dualAuthNoticeZh: '',
  dualAuthNoticeEn: '',
})

const auth = useAuthStore()
const workspace = useWorkspaceStore()
const switching = ref<Role | ''>('')

const roleNames: Record<Role, [string, string]> = {
  integrator: ['系统集成师', 'System Integrator'],
  data: ['数据管理员', 'Data Engineer'],
  iot: ['物联工程师', 'IoT Engineer'],
  adapter: ['协议适配岗', 'Protocol Adapter'],
  research: ['专业研究岗', 'Research Analyst'],
  duty: ['值守研判岗', 'Duty Operator'],
  authorizer: ['独立签发岗', 'Independent Authorizer'],
  field: ['现场运维岗', 'Field Operator'],
  viewer: ['只读访客', 'Viewer'],
  worker: ['后台作业岗', 'Background Worker'],
  config_assistant: ['AI 配置助手', 'AI Config Assistant'],
}

function roleLabel(role: Role) {
  const pair = roleNames[role] ?? [role, role]
  return workspace.t(`${pair[0]} (${role})`, `${pair[1]} (${role})`)
}

const currentRole = computed<Role | undefined>(() => auth.session?.role)
const hasAccess = computed(() => Boolean(currentRole.value && props.requiredRoles.includes(currentRole.value)))
const switchableRoles = computed<Role[]>(() => {
  const allowed = auth.session?.allowedRoles ?? []
  return props.requiredRoles.filter(role => allowed.includes(role))
})

const requiredSummary = computed(() => props.requiredRoles.map(roleLabel).join(' / '))

async function switchTo(role: Role) {
  if (switching.value) return
  switching.value = role
  try {
    await auth.switchContext({ role })
    ElMessage.success(workspace.t(`已切换至「${roleNames[role]?.[0] ?? role}」岗位`, `Switched to ${roleNames[role]?.[1] ?? role}`))
  } catch (error) {
    ElMessage.error(error instanceof Error ? error.message : workspace.t('切换岗位失败', 'Role switch failed'))
  } finally {
    switching.value = ''
  }
}
</script>

<template>
  <ElAlert
    v-if="auth.session && !hasAccess"
    class="role-action-guard"
    :type="switchableRoles.length ? 'warning' : 'info'"
    show-icon
    :closable="false"
    data-testid="role-action-guard"
  >
    <template #title>
      <div class="role-guard-row">
        <div class="role-guard-text">
          <template v-if="switchableRoles.length">
            {{
              workspace.t(
                `当前会话岗位为「${currentRole ? roleLabel(currentRole) : ''}」，${actionLabelZh}需使用：${requiredSummary}。`,
                `Current session role is ${currentRole ? roleLabel(currentRole) : ''}. ${actionLabelEn} requires: ${requiredSummary}.`,
              )
            }}
          </template>
          <template v-else>
            {{
              workspace.t(
                dualAuthNoticeZh || `当前账号不具备「${requiredSummary}」岗位授权，${actionLabelZh}需使用对应独立岗位账号登录操作。`,
                dualAuthNoticeEn || `This account is not granted ${requiredSummary}. Sign in with an authorized account for ${actionLabelEn}.`,
              )
            }}
          </template>
        </div>
        <div v-if="switchableRoles.length" class="role-guard-actions">
          <ElButton
            v-for="role in switchableRoles"
            :key="role"
            type="primary"
            size="small"
            :loading="switching === role"
            :disabled="auth.busy"
            :data-testid="`role-guard-switch-${role}`"
            @click="switchTo(role)"
          >
            {{ workspace.t(`一键切换为${roleNames[role]?.[0] ?? role}`, `Switch to ${roleNames[role]?.[1] ?? role}`) }}
          </ElButton>
        </div>
      </div>
    </template>
  </ElAlert>
</template>

<style scoped>
.role-action-guard {
  margin-bottom: 12px;
}

.role-guard-row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
}

.role-guard-text {
  font-size: 13px;
  line-height: 1.5;
}

.role-guard-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
</style>
