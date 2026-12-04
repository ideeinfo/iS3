<script setup lang="ts">
import ViewportTable from '../../components/ViewportTable.vue'
import { onBeforeUnmount, onMounted, ref } from 'vue'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import { PlatformError } from '../../api/platformClient'
const { api, auth, t, locale } = useWorkbench()
const state = ref<components['schemas']['ProjectMemberList']>()
const busy = ref(false)
const username = ref('')
const error = ref('')
const lifetime = new AbortController()
onBeforeUnmount(() => lifetime.abort())

async function update(action: 'list' | 'grant' | 'revoke', accountId?: string) {
  if (busy.value || (action === 'grant' && !username.value.trim())) return
  error.value = ''
  busy.value = true
  try {
    const signal = lifetime.signal
    const result = action === 'revoke'
      ? await api.json<components['schemas']['ProjectMemberList']>('/project-members/{accountId}', { method: 'DELETE', params: { accountId }, signal })
      : await api.json<components['schemas']['ProjectMemberList']>('/project-members', action === 'grant'
        ? { method: 'POST', body: { username: username.value.trim() }, signal } : { signal })
    if (!signal.aborted) { state.value = result; username.value = '' }
  } catch (e) {
    if (!lifetime.signal.aborted) error.value = e instanceof PlatformError && e.status === 403 && action !== 'list'
      ? t('当前账号或岗位无工程成员管理权限。','Your account or role cannot manage this project’s members.')
      : e instanceof PlatformError && e.code === 'ACCOUNT_NOT_FOUND' ? t('账号不存在或已停用。','Account not found or disabled.')
        : t('成员操作失败，请重试。','Member operation failed. Try again.')
  } finally { busy.value = false }
}
onMounted(() => update('list'))
</script>

<template>
  <ElCard shadow="never" data-testid="p01-members-panel">
    <template #header><div class="case-row"><h2 class="card-title">{{ t('工程成员', 'Project members') }}</h2>
      <ElButton size="small" :disabled="busy" @click="update('list')">{{ t('刷新', 'Refresh') }}</ElButton></div></template>
    <form class="case-row member-form" @submit.prevent="update('grant')">
      <label class="case-field">{{ t('账号', 'Account') }}
        <ElInput v-model="username" maxlength="254" data-testid="p01-member-account" /></label>
      <ElButton type="primary" native-type="submit" :disabled="busy || !state || !username.trim()">{{ t('授予访问', 'Grant access') }}</ElButton>
    </form>
    <ElAlert v-if="error" type="error" :title="error" :closable="false" />
    <ViewportTable v-if="state" :data="state.members">
      <ElTableColumn prop="displayName" :label="t('姓名','Name')" min-width="100" show-overflow-tooltip />
      <ElTableColumn prop="username" :label="t('账号','Account')" min-width="150" show-overflow-tooltip />
      <ElTableColumn :label="t('操作','Action')" width="88"><template #default="{row}">
        <ElPopconfirm :title="t('撤销该成员的工程访问权限？','Revoke project access for this member?')" @confirm="update('revoke', row.accountId)">
          <template #reference><ElButton link type="danger" :disabled="busy || row.accountId === auth.session?.accountId">{{ t('撤销','Revoke') }}</ElButton></template>
        </ElPopconfirm></template></ElTableColumn>
    </ViewportTable>
    <details v-if="state" class="member-history"><summary>{{ t('授权记录','Access history') }}</summary>
      <ul v-if="state.history.length"><li v-for="(item,index) in state.history" :key="index">
        {{ new Date(item.occurredAt).toLocaleString(locale) }} · {{ item.actor }} · {{ item.action === 'grantProjectMember' ? t('授予访问','Grant access') : t('撤销','Revoke') }} · {{ item.accountId }}
      </li></ul><p v-else>{{ t('暂无变更记录','No recorded changes') }}</p>
    </details>
  </ElCard>
</template>
<style scoped>
.member-form {align-items: end; margin-bottom: .75rem; flex-wrap: wrap}
.member-form .case-field {width: min(22rem, 100%)}
.member-history {margin-top: .75rem; overflow-wrap: anywhere}
.member-history ul {padding-inline-start: 1.2rem}
</style>
