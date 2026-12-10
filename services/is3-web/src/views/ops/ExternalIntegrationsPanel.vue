<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElAlert, ElButton, ElCard, ElForm, ElFormItem, ElInput, ElMessage, ElSwitch, ElTag } from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'

type IntegrationItem = components['schemas']['IntegrationConfigItem']
type IntegrationList = components['schemas']['IntegrationConfigList']
type IntegrationTestResult = components['schemas']['IntegrationTestResult']

const { api, auth, sessionKey, t } = useWorkbench()
const canManage = computed(() => auth.session?.role === 'project_admin')
const loading = ref(false)
const loadError = ref('')
const items = ref<IntegrationItem[]>([])
const savingProvider = ref('')
const testingProvider = ref('')
const testResults = reactive<Record<string, IntegrationTestResult | undefined>>({})

interface DraftState {
  enabled: boolean
  clientId: string
  accountId: string
  model: string
  secret: string
}

const drafts = reactive<Record<string, DraftState>>({
  cdse: { enabled: true, clientId: '', accountId: '', model: '', secret: '' },
  tianditu: { enabled: true, clientId: '', accountId: '', model: '', secret: '' },
  cloudflare_ai: { enabled: true, clientId: '', accountId: '', model: '@cf/meta/llama-3.1-8b-instruct', secret: '' },
})

function syncDrafts(list: IntegrationItem[]) {
  for (const item of list) {
    const key = String(item.provider)
    drafts[key] = {
      enabled: Boolean(item.enabled),
      clientId: item.config?.clientId ?? '',
      accountId: item.config?.accountId ?? '',
      model: item.config?.model ?? '@cf/meta/llama-3.1-8b-instruct',
      secret: '',
    }
  }
}

async function loadIntegrations() {
  if (!sessionKey.value) return
  loading.value = true
  loadError.value = ''
  try {
    const res = await api.json<IntegrationList>('/integrations')
    items.value = res.items ?? []
    syncDrafts(items.value)
  } catch (err) {
    loadError.value = err instanceof Error ? err.message : t('无法读取外部资源配置', 'Failed to load external integrations')
  } finally {
    loading.value = false
  }
}

watch(sessionKey, () => {
  void loadIntegrations()
}, { immediate: true })

function sourceLabel(source: string) {
  if (source === 'database') return t('已保存至平台库', 'Saved in DB')
  if (source === 'environment') return t('环境变量默认', 'Env default')
  return t('未配置', 'Not configured')
}

function sourceTagType(source: string): 'success' | 'info' | 'warning' {
  if (source === 'database') return 'success'
  if (source === 'environment') return 'info'
  return 'warning'
}

function secretLabel(provider: string) {
  if (provider === 'cdse') return t('OAuth Client Secret（留空保留原值）', 'OAuth Client Secret (leave blank to keep)')
  if (provider === 'tianditu') return t('天地图开发密钥 Token / tk（留空保留原值）', 'Tianditu Token / tk (leave blank to keep)')
  return t('Cloudflare API Token（留空保留原值）', 'Cloudflare API Token (leave blank to keep)')
}

async function saveProvider(provider: string) {
  if (!canManage.value) return
  const d = drafts[provider]
  if (!d) return
  savingProvider.value = provider
  try {
    const config: Record<string, string> = {}
    if (provider === 'cdse') {
      config.clientId = d.clientId.trim()
    } else if (provider === 'cloudflare_ai') {
      config.accountId = d.accountId.trim()
      config.model = d.model.trim() || '@cf/meta/llama-3.1-8b-instruct'
    }
    const updated = await api.json<IntegrationItem>('/integrations/{provider}', {
      method: 'PUT',
      params: { provider },
      body: {
        enabled: d.enabled,
        config,
        secret: d.secret.trim() || '',
      },
    })
    items.value = items.value.map(it => (String(it.provider) === provider ? updated : it))
    d.secret = ''
    ElMessage.success(t('外部资源配置已加密保存（已脱敏）', 'Integration configuration saved'))
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : t('保存失败', 'Save failed'))
  } finally {
    savingProvider.value = ''
  }
}

async function testProvider(provider: string) {
  if (!canManage.value) return
  testingProvider.value = provider
  try {
    const res = await api.json<IntegrationTestResult>('/integrations/{provider}/test', {
      method: 'POST',
      params: { provider },
    })
    testResults[provider] = res
    if (res.ok) {
      ElMessage.success(`${res.message} (${res.latencyMs} ms)`)
    } else {
      ElMessage.warning(`${res.message} (HTTP ${res.statusCode})`)
    }
    await loadIntegrations()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : t('连通性测试失败', 'Connectivity test failed'))
  } finally {
    testingProvider.value = ''
  }
}
</script>

<template>
  <section class="panel" data-testid="p24-external-integrations" v-loading="loading">
    <div class="panel-title">
      <h2>{{ t('外部数据源与 AI 资源配置', 'External GIS & AI Resource Configuration') }}</h2>
      <div class="actions">
        <ElTag size="small" type="info" effect="plain">
          {{ t('密钥仅服务端存储 · 界面全程脱敏', 'Secrets stored server-side · Masked in UI') }}
        </ElTag>
        <ElButton size="small" @click="loadIntegrations">{{ t('刷新状态', 'Refresh') }}</ElButton>
      </div>
    </div>

    <ElAlert
      v-if="loadError"
      type="warning"
      :closable="false"
      :title="loadError"
      style="margin-bottom: 12px;"
    />
    <ElAlert
      v-else-if="!canManage"
      type="info"
      :closable="false"
      :title="t('当前岗位仅可查看脱敏状态；修改凭据或发起连通性测试须切换至「工程与数据管理员」岗位。', 'Read-only view for current role. Switch to Project & Data Administrator to edit or test credentials.')"
      style="margin-bottom: 12px;"
    />

    <div class="integration-grid">
      <ElCard
        v-for="item in items"
        :key="String(item.provider)"
        shadow="never"
        class="integration-card"
        :data-testid="`p24-integration-${item.provider}`"
      >
        <template #header>
          <div class="card-header-row">
            <div>
              <strong>{{ item.label }}</strong>
              <div class="tag-row">
                <ElTag size="small" :type="sourceTagType(String(item.source))" effect="plain">
                  {{ sourceLabel(String(item.source)) }}
                </ElTag>
                <ElTag size="small" :type="item.hasSecret ? 'success' : 'warning'" effect="plain">
                  {{ item.hasSecret ? `${t('密钥已配置', 'Key set')} (${item.secretMask || '****'})` : t('未设置密钥', 'No key') }}
                </ElTag>
                <ElTag
                  v-if="item.lastTestStatus"
                  size="small"
                  :type="item.lastTestStatus === 'ok' ? 'success' : 'danger'"
                >
                  {{ item.lastTestStatus === 'ok' ? t('最近探活正常', 'Last test OK') : t('最近探活异常', 'Last test failed') }}
                </ElTag>
              </div>
            </div>
            <ElSwitch
              v-model="drafts[String(item.provider)].enabled"
              :disabled="!canManage"
              :active-text="t('启用', 'On')"
              :inactive-text="t('停用', 'Off')"
            />
          </div>
        </template>

        <ElForm label-position="top" size="small" @submit.prevent="saveProvider(String(item.provider))">
          <ElFormItem v-if="item.provider === 'cdse'" :label="t('CDSE OAuth Client ID', 'CDSE OAuth Client ID')">
            <ElInput
              v-model="drafts.cdse.clientId"
              :disabled="!canManage"
              placeholder="sh-xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"
              data-testid="p24-cdse-client-id"
            />
          </ElFormItem>

          <template v-if="item.provider === 'cloudflare_ai'">
            <ElFormItem :label="t('Cloudflare Account ID', 'Cloudflare Account ID')">
              <ElInput
                v-model="drafts.cloudflare_ai.accountId"
                :disabled="!canManage"
                data-testid="p24-cf-account-id"
              />
            </ElFormItem>
            <ElFormItem :label="t('默认推理模型 (Model ID)', 'Default Workers AI Model')">
              <ElInput
                v-model="drafts.cloudflare_ai.model"
                :disabled="!canManage"
                placeholder="@cf/meta/llama-3.1-8b-instruct"
                data-testid="p24-cf-model"
              />
            </ElFormItem>
          </template>

          <ElFormItem :label="secretLabel(String(item.provider))">
            <ElInput
              v-model="drafts[String(item.provider)].secret"
              type="password"
              show-password
              autocomplete="new-password"
              :disabled="!canManage"
              :placeholder="item.hasSecret ? t('已安全存储，留空则保持不变', 'Stored securely; leave blank to keep') : t('请输入密钥或 Token', 'Enter secret or token')"
              :data-testid="`p24-${item.provider}-secret`"
            />
          </ElFormItem>

          <div class="card-actions">
            <ElButton
              type="primary"
              native-type="submit"
              :disabled="!canManage"
              :loading="savingProvider === String(item.provider)"
              :data-testid="`p24-save-${item.provider}`"
            >
              {{ t('保存配置', 'Save') }}
            </ElButton>
            <ElButton
              plain
              :disabled="!canManage"
              :loading="testingProvider === String(item.provider)"
              :data-testid="`p24-test-${item.provider}`"
              @click="testProvider(String(item.provider))"
            >
              {{ t('测试连通性', 'Test connection') }}
            </ElButton>
          </div>
        </ElForm>

        <p
          v-if="testResults[String(item.provider)] || item.lastTestMessage"
          class="test-feedback"
          :data-testid="`p24-result-${item.provider}`"
        >
          <template v-if="testResults[String(item.provider)]">
            {{ testResults[String(item.provider)]?.ok ? '✅' : '⚠️' }}
            {{ testResults[String(item.provider)]?.message }}
            ({{ testResults[String(item.provider)]?.latencyMs }} ms)
          </template>
          <template v-else>
            {{ item.lastTestMessage }}
          </template>
        </p>
      </ElCard>
    </div>
  </section>
</template>

<style scoped>
.integration-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(300px, 1fr));
  gap: 12px;
}
.card-header-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 10px;
}
.tag-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}
.card-actions {
  display: flex;
  gap: 8px;
  margin-top: 8px;
}
.test-feedback {
  margin: 10px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
