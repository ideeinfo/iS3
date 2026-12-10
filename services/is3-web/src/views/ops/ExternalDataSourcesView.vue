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
  secret: string
}

const drafts = reactive<Record<string, DraftState>>({
  cdse: { enabled: true, clientId: '', secret: '' },
  tianditu: { enabled: true, clientId: '', secret: '' },
})

function syncDrafts(list: IntegrationItem[]) {
  for (const item of list) {
    const key = String(item.provider)
    drafts[key] = {
      enabled: Boolean(item.enabled),
      clientId: item.config?.clientId ?? '',
      secret: '',
    }
  }
}

async function loadDataSources() {
  if (!sessionKey.value) return
  loading.value = true
  loadError.value = ''
  try {
    const res = await api.json<IntegrationList>('/integrations', { query: { category: 'data_source' } })
    items.value = res.items ?? []
    syncDrafts(items.value)
  } catch (err) {
    loadError.value = err instanceof Error ? err.message : t('无法读取外部数据源配置', 'Failed to load external data sources')
  } finally {
    loading.value = false
  }
}

watch(sessionKey, () => {
  void loadDataSources()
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

function providerDesc(provider: string) {
  if (provider === 'cdse') {
    return t(
      '用于按项目经纬度边界在线检索并拉取 Copernicus DEM 与 Sentinel-2 L2A 多光谱影像。',
      'Retrieve Copernicus DEM and Sentinel-2 L2A imagery online by project bounding box.'
    )
  }
  return t(
    '提供中国境内高速访问的 WMTS 卫星影像底图与注记服务，作为三维场景默认在线底图。',
    'High-speed WMTS satellite imagery and annotation basemap service for 3D scenes.'
  )
}

function secretLabel(provider: string) {
  if (provider === 'cdse') return t('OAuth Client Secret（留空保留原值）', 'OAuth Client Secret (leave blank to keep)')
  return t('天地图开发密钥 Token / tk（留空保留原值）', 'Tianditu Token / tk (leave blank to keep)')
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
    ElMessage.success(t('外部数据源配置已加密保存（界面脱敏）', 'External data source saved'))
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
    await loadDataSources()
  } catch (err) {
    ElMessage.error(err instanceof Error ? err.message : t('连通性测试失败', 'Connectivity test failed'))
  } finally {
    testingProvider.value = ''
  }
}
</script>

<template>
  <section class="view" data-testid="p26-data-sources-view" v-loading="loading">
    <section class="panel">
      <div class="panel-title">
        <div>
          <h2>{{ t('外部数据源配置', 'External Data Sources') }}</h2>
          <p class="hint">
            {{ t('集中管理在线遥感影像、高程数据与地理底图接入凭据。所有密钥仅在服务端存储，界面全程脱敏。', 'Manage online remote sensing, DEM, and basemap credentials. All secrets are stored server-side and masked in the UI.') }}
          </p>
        </div>
        <div class="actions">
          <ElTag size="small" type="info" effect="plain">
            {{ t('密钥仅服务端存储 · 留空不覆盖', 'Server-side secrets · Blank keeps existing') }}
          </ElTag>
          <ElButton size="small" data-testid="p26-refresh" @click="loadDataSources">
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
        data-testid="p26-readonly-banner"
        :title="t('当前岗位仅可查看脱敏状态；修改凭据或发起连通性测试须切换至「工程与数据管理员」岗位。', 'Read-only view for current role. Switch to Project and Data Administrator to edit or test credentials.')"
        style="margin-bottom: 12px;"
      />

      <div class="datasource-grid">
        <ElCard
          v-for="item in items"
          :key="String(item.provider)"
          shadow="never"
          class="datasource-card"
          :data-testid="`p26-card-${item.provider}`"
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

          <p class="provider-desc">{{ providerDesc(String(item.provider)) }}</p>

          <ElForm label-position="top" size="small" @submit.prevent="saveProvider(String(item.provider))">
            <ElFormItem v-if="item.provider === 'cdse'" :label="t('CDSE OAuth Client ID', 'CDSE OAuth Client ID')">
              <ElInput
                v-model="drafts.cdse.clientId"
                :disabled="!canManage"
                placeholder="sh-xxxxxxxx-xxxx-xxxx-xxxx-xxxxxxxxxxxx"
                data-testid="p26-cdse-client-id"
              />
            </ElFormItem>

            <ElFormItem :label="secretLabel(String(item.provider))">
              <ElInput
                v-model="drafts[String(item.provider)].secret"
                type="password"
                show-password
                autocomplete="new-password"
                :disabled="!canManage"
                :placeholder="item.hasSecret ? t('已安全存储，留空则保持不变', 'Stored securely; leave blank to keep') : t('请输入密钥或 Token', 'Enter secret or token')"
                :data-testid="`p26-${item.provider}-secret`"
              />
            </ElFormItem>

            <div class="card-actions">
              <ElButton
                type="primary"
                native-type="submit"
                :disabled="!canManage"
                :loading="savingProvider === String(item.provider)"
                :data-testid="`p26-save-${item.provider}`"
              >
                {{ t('保存配置', 'Save') }}
              </ElButton>
              <ElButton
                plain
                :disabled="!canManage"
                :loading="testingProvider === String(item.provider)"
                :data-testid="`p26-test-${item.provider}`"
                @click="testProvider(String(item.provider))"
              >
                {{ t('测试连通性', 'Test connection') }}
              </ElButton>
            </div>
          </ElForm>

          <p
            v-if="testResults[String(item.provider)] || item.lastTestMessage"
            class="test-feedback"
            :data-testid="`p26-result-${item.provider}`"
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
.datasource-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(340px, 1fr));
  gap: 14px;
}
.card-header-row {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
}
.tag-row {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 6px;
}
.provider-desc {
  margin: 0 0 12px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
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
