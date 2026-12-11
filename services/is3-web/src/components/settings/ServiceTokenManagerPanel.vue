<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { r1Error } from '../../api/r1Errors'
import { useWorkbench } from '../../workbench/context'
import { roleName, type AccessUser } from './accessRoles'
import type { components } from '../../generated/platform.openapi'

type Token = components['schemas']['R1Token']
type Issued = components['schemas']['R1IssuedToken']
type TokenRole = components['schemas']['R1TokenIssue']['roleName']
const props = defineProps<{ users: AccessUser[] }>()
const { api, project, t } = useWorkbench()
const tokens = ref<Token[]>([])
const loading = ref(false)
const saving = ref(false)
const error = ref('')
const modal = ref(false)
const showing = ref(false)
const issued = ref<Issued>()
const form = ref<{ name: string; accountId: string; roleName?: TokenRole; projectScope: string[]; expiresInDays?: number }>({
  name: '', accountId: '', projectScope: [],
})
const account = computed(() => props.users.find(item => String(item.accountId) === String(form.value.accountId)))
const roles = computed<TokenRole[]>(() => {
  const mapping: Partial<Record<string, TokenRole>> = { adapter: 'iot_ingest_bot', config_assistant: 'ai_assistant',
    viewer: 'viewer', iot_engineer: 'iot_engineer', project_admin: 'project_admin' }
  return (account.value?.allowedRoles ?? []).flatMap(role => mapping[role] ? [mapping[role]!] : [])
})
watch(roles, entries => {
  if (!form.value.roleName || !entries.includes(form.value.roleName)) form.value.roleName = entries[0]
})

async function load() {
  loading.value = true
  try { tokens.value = (await api.json<{ items: Token[] }>('/admin/service-tokens')).items }
  catch (failure) { error.value = r1Error(failure, t) }
  finally { loading.value = false }
}
onMounted(load)

function open() {
  error.value = ''
  form.value = { name: '', accountId: '', projectScope: [String(project.currentProjectId)].filter(Boolean) }
  modal.value = true
}

async function issue() {
  if (!form.value.roleName || saving.value) return
  saving.value = true
  error.value = ''
  try {
    issued.value = await api.json<Issued>('/admin/service-tokens', { method: 'POST', body: form.value })
    modal.value = false
    showing.value = true
    await load()
  } catch (failure) { error.value = r1Error(failure, t) }
  finally { saving.value = false }
}

async function revoke(row: Token) {
  try {
    await ElMessageBox.confirm(t('此令牌将立即失效。', 'This token will stop working immediately.'), row.name,
      { type: 'warning', confirmButtonText: t('吊销令牌', 'Revoke token'), cancelButtonText: t('取消', 'Cancel') })
  } catch { return }
  error.value = ''
  try {
    await api.json('/admin/service-tokens/{tokenId}/revoke', { method: 'POST', params: { tokenId: String(row.tokenId) } })
    await load()
  } catch (failure) { error.value = r1Error(failure, t) }
}

function expired(row: Token) {
  return !!row.expiresAt && Date.parse(row.expiresAt) <= Date.now()
}

async function copy() {
  if (!issued.value) return
  try {
    await navigator.clipboard.writeText(issued.value.plainToken)
    ElMessage.success(t('令牌已复制', 'Token copied'))
  } catch { ElMessage.warning(t('请选择令牌文本并手动复制。', 'Select the token text and copy it manually.')) }
}
</script>

<template>
  <div class="case-stack" data-testid="p28-tokens">
    <div class="case-row token-header">
      <h2>{{ t('服务访问令牌', 'Service access tokens') }}</h2>
      <ElButton type="primary" size="small" data-testid="p28-token-create" @click="open">{{ t('签发令牌', 'Issue token') }}</ElButton>
    </div>
    <ElAlert :title="t('服务令牌绑定账号、岗位和工程范围，签发时仅显示一次原文。', 'Tokens are scoped to an account, role and projects. Their value appears once at issuance.')"
      type="info" show-icon :closable="false" />
    <ElAlert v-if="error && !modal" :title="error" type="error" :closable="false" />
    <ElTable v-loading="loading" :data="tokens" row-key="tokenId" size="small" :empty-text="t('暂无服务令牌。', 'No service tokens.')">
      <ElTableColumn prop="name" :label="t('令牌名称', 'Token name')" min-width="140" />
      <ElTableColumn prop="tokenPrefix" :label="t('前缀', 'Prefix')" min-width="125">
        <template #default="{ row }"><code>{{ row.tokenPrefix }}…</code></template>
      </ElTableColumn>
      <ElTableColumn :label="t('岗位与工程', 'Role and projects')" min-width="195">
        <template #default="{ row }">{{ roleName(row.roleName, t) }}<br><small>{{ row.projectScope.join(' · ') }}</small></template>
      </ElTableColumn>
      <ElTableColumn :label="t('最后使用', 'Last used')" min-width="142">
        <template #default="{ row }">{{ row.lastUsedAt ? new Date(row.lastUsedAt).toLocaleString() : '—' }}</template>
      </ElTableColumn>
      <ElTableColumn :label="t('状态', 'Status')" min-width="85">
        <template #default="{ row }">
          <ElTag size="small" :type="row.revokedAt || expired(row) ? 'info' : 'success'">
            {{ row.revokedAt ? t('已吊销', 'Revoked') : expired(row) ? t('已过期', 'Expired') : t('有效', 'Active') }}
          </ElTag>
        </template>
      </ElTableColumn>
      <ElTableColumn :label="t('操作', 'Actions')" min-width="80">
        <template #default="{ row }"><ElButton v-if="!row.revokedAt" type="danger" link
          :data-testid="'p28-token-revoke-' + String(row.tokenId)" @click="revoke(row)">{{ t('吊销', 'Revoke') }}</ElButton></template>
      </ElTableColumn>
    </ElTable>
    <ElDialog v-model="modal" :title="t('签发服务令牌', 'Issue a service token')" width="min(535px, 94vw)">
      <ElAlert v-if="error" :title="error" type="error" :closable="false" />
      <ElForm label-position="top" @submit.prevent="issue">
        <ElFormItem :label="t('令牌名称', 'Token name')" required><ElInput v-model.trim="form.name" data-testid="p28-token-name" /></ElFormItem>
        <ElFormItem :label="t('账号', 'Account')" required><ElSelect v-model="form.accountId" filterable data-testid="p28-token-account">
          <ElOption v-for="user in users.filter(item => item.status === 'active')" :key="String(user.accountId)"
            :value="String(user.accountId)" :label="user.displayName + ' · ' + user.username" />
        </ElSelect></ElFormItem>
        <ElFormItem :label="t('岗位', 'Role')" required><ElSelect v-model="form.roleName" data-testid="p28-token-role">
          <ElOption v-for="role in roles" :key="role" :value="role" :label="roleName(role, t)" />
        </ElSelect></ElFormItem>
        <ElFormItem :label="t('指定工程', 'Project scope')" required><ElSelect v-model="form.projectScope" multiple filterable>
          <ElOption v-for="item in project.projects" :key="String(item.projectId)" :value="String(item.projectId)" :label="t(item.name, item.nameEn)" />
        </ElSelect></ElFormItem>
        <ElFormItem :label="t('有效天数（留空长期有效）', 'Days until expiry (optional)')">
          <ElInputNumber v-model="form.expiresInDays" :min="1" :precision="0" :controls="false" />
        </ElFormItem>
      </ElForm>
      <template #footer>
        <ElButton @click="modal = false">{{ t('取消', 'Cancel') }}</ElButton>
        <ElButton type="primary" :loading="saving" :disabled="!form.name || !form.accountId || !form.roleName || !form.projectScope.length"
          data-testid="p28-token-submit" @click="issue">{{ t('签发令牌', 'Issue token') }}</ElButton>
      </template>
    </ElDialog>
    <ElDialog v-model="showing" :title="t('保存服务令牌', 'Save the service token')" width="min(560px, 94vw)" destroy-on-close
      @closed="issued = undefined">
      <ElAlert :title="t('此令牌仅显示一次。请立即复制并安全保存。', 'This token is shown once. Copy it now and store it securely.')"
        type="warning" show-icon :closable="false" />
      <ElInput v-if="issued" :model-value="issued.plainToken" readonly class="issued-token" data-testid="p28-plain-token" />
      <template #footer>
        <ElButton type="primary" @click="copy">{{ t('复制', 'Copy') }}</ElButton>
        <ElButton @click="showing = false">{{ t('完成', 'Done') }}</ElButton>
      </template>
    </ElDialog>
  </div>
</template>

<style scoped>
.token-header { justify-content: space-between; }
.issued-token { margin-top: 12px; font-family: monospace; }
</style>
