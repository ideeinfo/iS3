<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElAlert, ElButton, ElCard, ElForm, ElFormItem, ElInput, ElMessage, ElOption, ElSelect, ElSwitch, ElTag } from 'element-plus'
import type { components } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'

type IntegrationItem = components['schemas']['IntegrationConfigItem']
type IntegrationList = components['schemas']['IntegrationConfigList']
type IntegrationTestResult = components['schemas']['IntegrationTestResult']

const { api, auth, sessionKey, t } = useWorkbench()
const router = useRouter()
const canManage = computed(() => auth.session?.role === 'project_admin')
const loading = ref(false)
const loadError = ref('')
const items = ref<IntegrationItem[]>([])
const savingProvider = ref('')
const testingProvider = ref('')
const settingDefault = ref('')
const testResults = reactive<Record<string, IntegrationTestResult | undefined>>({})

interface AiDraftState {
  enabled: boolean
  baseUrl: string
  accountId: string
  model: string
  secret: string
}

const drafts = reactive<Record<string, AiDraftState>>({
  openai: { enabled: true, baseUrl: 'https://api.openai.com/v1', accountId: '', model: 'gpt-4o-mini', secret: '' },
  gemini: { enabled: true, baseUrl: 'https://generativelanguage.googleapis.com/v1beta', accountId: '', model: 'gemini-2.5-flash', secret: '' },
  deepseek: { enabled: true, baseUrl: 'https://api.deepseek.com/v1', accountId: '', model: 'deepseek-chat', secret: '' },
  qwen: { enabled: true, baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1', accountId: '', model: 'qwen-plus', secret: '' },
  cloudflare_ai: { enabled: true, baseUrl: 'https://api.cloudflare.com/client/v4', accountId: '', model: '@cf/meta/llama-3.1-8b-instruct', secret: '' },
})

const defaultProviderItem = computed(() => items.value.find(it => it.isDefault))
const configuredCount = computed(() => items.value.filter(it => it.configured).length)

function syncDrafts(list: IntegrationItem[]) {
  for (const item of list) {
    const key = String(item.provider)
    drafts[key] = {
      enabled: Boolean(item.enabled),
      baseUrl: item.config?.baseUrl || item.defaultEndpoint || '',
      accountId: item.config?.accountId ?? '',
      model: item.config?.model || item.recommendedModels?.[0] || '',
      secret: '',
    }
  }
}

async function loadAiProviders() {
  if (!sessionKey.value) return
  loading.value = true
  loadError.value = ''
  try {
    const res = await api.json<IntegrationList>('/integrations', { query: { category: 'ai_provider' } })
    items.value = res.items ?? []
    syncDrafts(items.value)
  } catch (err) {
    loadError.value = err instanceof Error ? err.message : t('无法读取 AI 模型配置', 'Failed to load AI providers')
  } finally {
    loading.value = false
  }
}

watch(sessionKey, () => {
  void loadAiProviders()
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
  if (provider === 'cloudflare_ai') return t('Cloudflare API Token（留空保留原值）', 'Cloudflare API Token (leave blank to keep)')
  return t('API Key（留空保留原值）', 'API Key (leave blank to keep)')
}

async function saveProvider(provider: string, makeDefault?: boolean) {
  if (!canManage.value) return
  const d = drafts[provider]
  if (!d) return
  if (makeDefault) {
    settingDefault.value = provider
  } else {
    savingProvider.value = provider
  }
  try {
    const config: Record<string, string> = {
      model: d.model.trim(),
    }
    if (provider === 'cloudflare_ai') {
      config.accountId = d.accountId.trim()
    } else {
      config.baseUrl = d.baseUrl.trim()
    }
    await api.json<IntegrationItem>('/integrations/{provider}', {
      method: 'PUT',
      params: { provider },
      body: {
        enabled: makeDefault ? true : d.enabled,
        config,
        secret: d.secret.trim() || '',
        ...(makeDefault !== undefined ? { isDefault: makeDefault } : {}),
      },
    })
    d.secret = ''
    ElMessage.success(
      makeDefault
        ? t('已切换全局默认 AI 模型厂商', 'Global default AI provider updated')
        : t('AI 模型配置已安全保存（界面脱敏）', 'AI provider configuration saved')
    )
    await loadAiProviders()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : t('保存失败', 'Save failed'))
  } finally {
    savingProvider.value = ''
    settingDefault.value = ''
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
    await loadAiProviders()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : t('连通性测试失败', 'Connectivity test failed'))
  } finally {
    testingProvider.value = ''
  }
}
</script>

<template>
  <section class="view" data-testid="p27-ai-models-view" v-loading="loading">
    <section class="panel">
      <div class="panel-title">
        <div>
          <h2>{{ t('AI 模型配置', 'AI Model Providers') }}</h2>
          <p class="hint">
            {{ t('统一管理 OpenAI、Google Gemini、DeepSeek、Qwen 通义千问与 Cloudflare Workers AI 接入凭据，支持自定义中转地址、推荐模型与全局默认切换。', 'Manage OpenAI, Google Gemini, DeepSeek, Qwen, and Cloudflare Workers AI credentials with custom endpoints, recommended models, and global default selection.') }}
          </p>
        </div>
        <div class="actions">
          <ElTag size="small" type="success" effect="plain" data-testid="p27-configured-count">
            {{ t(`已接入 ${configuredCount} / ${items.length} 家厂商`, `${configuredCount} / ${items.length} configured`) }}
          </ElTag>
          <ElTag v-if="defaultProviderItem" size="small" type="primary" data-testid="p27-default-badge">
            {{ t('当前默认', 'Default') }}: {{ defaultProviderItem.label }}
          </ElTag>
          <ElButton size="small" data-testid="p27-refresh" @click="loadAiProviders">
            {{ t('刷新状态', 'Refresh') }}
          </ElButton>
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
        data-testid="p27-readonly-banner"
        :title="t('当前岗位仅可查看脱敏状态；修改 API Key、切换默认厂商或测试连通性须切换至「工程与数据管理员」岗位。', 'Read-only view for current role. Switch to Project and Data Administrator to edit keys, change default provider, or test connectivity.')"
        style="margin-bottom: 12px;"
      />

      <div class="ai-grid">
        <ElCard
          v-for="item in items"
          :key="String(item.provider)"
          shadow="never"
          class="ai-card"
          :class="{ 'is-default': item.isDefault }"
          :data-testid="`p27-card-${item.provider}`"
        >
          <template #header>
            <div class="card-header-row">
              <div>
                <div class="title-line">
                  <strong>{{ item.label }}</strong>
                  <ElTag v-if="item.isDefault" size="small" type="primary" effect="dark" :data-testid="`p27-default-tag-${item.provider}`">
                    {{ t('全局默认', 'Default') }}
                  </ElTag>
                </div>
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
            <ElFormItem
              v-if="item.provider === 'cloudflare_ai'"
              :label="t('Cloudflare Account ID', 'Cloudflare Account ID')"
            >
              <ElInput
                v-model="drafts.cloudflare_ai.accountId"
                :disabled="!canManage"
                placeholder="xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
                data-testid="p27-cloudflare_ai-account-id"
              />
            </ElFormItem>

            <ElFormItem
              v-else
              :label="t('接口地址（代理须在部署环境登记）', 'API Base URL (proxy registered by deployment)')"
            >
              <ElInput
                v-model="drafts[String(item.provider)].baseUrl"
                :disabled="!canManage"
                :placeholder="item.defaultEndpoint || ''"
                :data-testid="`p27-${item.provider}-base-url`"
              />
            </ElFormItem>
            <ElButton v-if="item.configured && item.enabled" link type="primary" data-testid="p27-open-assistant"
              @click="router.push({ path: '/agent/studio', query: { provider: String(item.provider) } })">
              {{ t('在工程助手中使用', 'Use in the engineering assistant') }}
            </ElButton>

            <ElFormItem :label="t('默认模型（可下拉选择或直接输入自定义模型名）', 'Default Model (select or type custom model)')">
              <ElSelect
                v-model="drafts[String(item.provider)].model"
                filterable
                allow-create
                default-first-option
                :disabled="!canManage"
                style="width: 100%;"
                :data-testid="`p27-${item.provider}-model`"
              >
                <ElOption
                  v-for="m in (item.recommendedModels ?? [])"
                  :key="m"
                  :label="m"
                  :value="m"
                />
              </ElSelect>
            </ElFormItem>

            <ElFormItem :label="secretLabel(String(item.provider))">
              <ElInput
                v-model="drafts[String(item.provider)].secret"
                type="password"
                show-password
                autocomplete="new-password"
                :disabled="!canManage"
                :placeholder="item.hasSecret ? t('已安全存储，留空则保持不变', 'Stored securely; leave blank to keep') : t('请输入 API Key 或 Token', 'Enter API Key or Token')"
                :data-testid="`p27-${item.provider}-secret`"
              />
            </ElFormItem>

            <div class="card-actions">
              <ElButton
                type="primary"
                native-type="submit"
                :disabled="!canManage"
                :loading="savingProvider === String(item.provider)"
                :data-testid="`p27-save-${item.provider}`"
              >
                {{ t('保存配置', 'Save') }}
              </ElButton>
              <ElButton
                plain
                :disabled="!canManage"
                :loading="testingProvider === String(item.provider)"
                :data-testid="`p27-test-${item.provider}`"
                @click="testProvider(String(item.provider))"
              >
                {{ t('测试连通性', 'Test') }}
              </ElButton>
              <ElButton
                v-if="!item.isDefault"
                plain
                type="success"
                :disabled="!canManage"
                :loading="settingDefault === String(item.provider)"
                :data-testid="`p27-set-default-${item.provider}`"
                @click="saveProvider(String(item.provider), true)"
              >
                {{ t('设为默认', 'Set default') }}
              </ElButton>
            </div>
          </ElForm>

          <p
            v-if="testResults[String(item.provider)] || item.lastTestMessage"
            class="test-feedback"
            :data-testid="`p27-result-${item.provider}`"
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
  </section>
</template>

<style scoped>
.ai-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(330px, 1fr));
  gap: 14px;
}
.ai-card.is-default {
  border-color: var(--el-color-primary);
}
.card-header-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 10px;
}
.title-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}
.tag-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}
.card-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 8px;
}
.test-feedback {
  margin: 10px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
