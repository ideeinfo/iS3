<script setup lang="ts">
import { computed } from 'vue'
import { ElAlert } from 'element-plus'
import { useAuthStore, type Role } from '../stores/auth'
import { useWorkspaceStore } from '../stores/workspace'
import { zhCN } from '../locales/zh-CN'
import { enUS } from '../locales/en-US'

const props = withDefaults(defineProps<{
  requiredRoles: Role[]
  actionLabelZh?: string
  actionLabelEn?: string
  dualAuthNoticeZh?: string
  dualAuthNoticeEn?: string
}>(), {
  actionLabelZh: '此操作',
  actionLabelEn: 'This action',
  dualAuthNoticeZh: '',
  dualAuthNoticeEn: '',
})

const auth = useAuthStore()
const workspace = useWorkspaceStore()
const needsRole = computed(() => auth.session && !props.requiredRoles.includes(auth.session.role))
const canSwitch = computed(() => props.requiredRoles.some(role => auth.session?.allowedRoles.includes(role)))
const notice = computed(() => {
  const zh = props.requiredRoles.map(role => zhCN[role]).join('、')
  const en = props.requiredRoles.map(role => enUS[role]).join(' or ')
  if (canSwitch.value) {
    return workspace.t(`${props.actionLabelZh}需要${zh}岗位。可在顶部切换。`,
      `${props.actionLabelEn} requires the ${en} role. Switch at the top of the workspace.`)
  }
  return workspace.t(props.dualAuthNoticeZh || `${props.actionLabelZh}需要${zh}岗位。请使用有该权限的账号。`,
    props.dualAuthNoticeEn || `${props.actionLabelEn} requires the ${en} role. Sign in with an authorized account.`)
})
</script>

<template>
  <ElAlert v-if="needsRole" class="role-action-guard" :title="notice" :type="canSwitch ? 'warning' : 'info'"
    show-icon :closable="false" data-testid="role-action-guard" />
</template>

<style scoped>
.role-action-guard { margin-bottom: 12px; }
</style>
