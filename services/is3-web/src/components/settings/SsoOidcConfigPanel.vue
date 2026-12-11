<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'
import { r1Error } from '../../api/r1Errors'
import { useWorkbench } from '../../workbench/context'
import { humanRoles, roleName } from './accessRoles'
import type { components } from '../../generated/platform.openapi'

type View = components['schemas']['R1Oidc']
type Discovery = components['schemas']['R1OidcDiscovery']
const { api, t } = useWorkbench()
const form = ref<View>()
const secret = ref('')
const error = ref('')
const result = ref<Discovery>()
const busy = ref<'load' | 'save' | 'test'>()
async function load() {
  busy.value = 'load'
  error.value = ''
  try { form.value = await api.json<View>('/admin/sso/oidc') }
  catch (failure) { error.value = r1Error(failure, t) }
  finally { busy.value = undefined }
}
onMounted(load)
async function save() {
  const current = form.value
  if (!current || busy.value) return
  const { enabled, providerName, issuerUrl, clientId, scopes, roleClaimPath, defaultRole, autoProvision } = current
  busy.value = 'save'
  error.value = ''
  result.value = undefined
  try {
    form.value = await api.json<View>('/admin/sso/oidc', { method: 'PUT',
      body: { enabled, providerName, issuerUrl, clientId, scopes, roleClaimPath, defaultRole, autoProvision, clientSecret: secret.value || undefined },
    })
    secret.value = ''
    ElMessage.success(t('OIDC 配置已保存', 'OIDC configuration saved'))
  } catch (failure) { error.value = r1Error(failure, t) }
  finally { busy.value = undefined }
}
async function discover() {
  busy.value = 'test'
  result.value = undefined
  error.value = ''
  try { result.value = await api.json<Discovery>('/admin/sso/oidc/test', { method: 'POST' }) }
  catch (failure) { error.value = r1Error(failure, t) }
  finally { busy.value = undefined }
}
</script>

<template>
  <section v-loading="busy === 'load'" class="oidc-layout" data-testid="p28-oidc">
    <ElCard shadow="never">
      <template #header><h2>{{ t('企业 OIDC 单点登录配置', 'Enterprise OIDC configuration') }}</h2></template>
      <ElAlert v-if="error" :title="error" type="error" :closable="false" />
      <ElButton v-if="!form && !busy" @click="load">{{ t('重试', 'Retry') }}</ElButton>
      <ElForm v-if="form" label-position="top" @submit.prevent="save">
        <ElFormItem :label="t('启用 OIDC 配置', 'Enable OIDC configuration')"><ElSwitch v-model="form.enabled" /></ElFormItem>
        <ElFormItem :label="t('身份提供方', 'Provider name')" required><ElInput v-model.trim="form.providerName" /></ElFormItem>
        <ElFormItem label="Issuer URL"><ElInput v-model.trim="form.issuerUrl" data-testid="p28-oidc-issuer" /></ElFormItem>
        <ElFormItem label="Client ID"><ElInput v-model.trim="form.clientId" data-testid="p28-oidc-client-id" /></ElFormItem>
        <ElFormItem label="Client Secret">
          <ElInput v-model="secret" type="password" autocomplete="new-password" show-password data-testid="p28-oidc-secret"
            :placeholder="form.clientSecretMask || t('输入客户端密钥', 'Enter the client secret')" />
          <small v-if="form.hasClientSecret" data-testid="p28-oidc-mask">{{ t('已保存', 'Saved') }} {{ form.clientSecretMask }} ·
            {{ t('留空保持当前密钥', 'Leave blank to keep the current secret') }}</small>
        </ElFormItem>
        <ElFormItem label="Scopes"><ElInput v-model.trim="form.scopes" /></ElFormItem>
        <ElFormItem :label="t('岗位声明路径', 'Role claim path')"><ElInput v-model.trim="form.roleClaimPath" /></ElFormItem>
        <ElFormItem :label="t('默认岗位', 'Default role')"><ElSelect v-model="form.defaultRole">
          <ElOption v-for="role in humanRoles" :key="role" :value="role" :label="roleName(role, t)" />
        </ElSelect></ElFormItem>
        <ElFormItem :label="t('自动开通账号', 'Auto-provision accounts')"><ElSwitch v-model="form.autoProvision" /></ElFormItem>
        <ElButton type="primary" :loading="busy === 'save'" :disabled="!!busy" data-testid="p28-oidc-save" @click="save">{{ t('保存配置', 'Save configuration') }}</ElButton>
      </ElForm>
    </ElCard>
    <ElCard shadow="never">
      <template #header><h2>{{ t('Discovery 连通性测试', 'Discovery connectivity test') }}</h2></template>
      <p class="case-caption">{{ t('读取已保存 Issuer 的发现文档并验证认证端点和密钥集地址。', 'Validate the saved issuer’s discovery document and its authorization and key set endpoints.') }}</p>
      <ElButton :loading="busy === 'test'" :disabled="!!busy || !form?.issuerUrl" data-testid="p28-oidc-test" @click="discover">{{ t('测试连接', 'Test connection') }}</ElButton>
      <ElDescriptions v-if="result" :column="1" border class="oidc-result" data-testid="p28-oidc-result">
        <ElDescriptionsItem label="Authorization Endpoint">{{ result.authorizationEndpoint }}</ElDescriptionsItem>
        <ElDescriptionsItem label="JWKS URI">{{ result.jwksUri }}</ElDescriptionsItem>
      </ElDescriptions>
    </ElCard>
  </section>
</template>

<style scoped>
.oidc-layout { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); align-items: start; gap: 12px; }
.oidc-result { margin-top: 12px; overflow-wrap: anywhere; }
.el-alert { margin-bottom: 10px; }
@media (max-width: 850px) { .oidc-layout { grid-template-columns: 1fr; } }
</style>
