<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { Bell } from 'lucide-vue-next'
import { ElAlert, ElBadge, ElButton, ElPopover, ElTag } from 'element-plus'
import { PlatformError } from '../api/platformClient'
import type { components } from '../generated/platform.openapi'
import { useWorkbench } from '../workbench/context'

const { api, auth, monitoring, sessionKey, t } = useWorkbench()
const router = useRouter()
const { alerts, connected } = monitoring
const open = ref(false)
const sending = ref('')
const error = ref('')
const mayTriage = computed(() => auth.session?.role === 'operator')
const severity = computed(() => ({
  notice: t('注意', 'Advisory'), warning: t('预警', 'Warning'),
  alarm: t('告警', 'Alarm'), critical: t('危急', 'Critical'),
}))
watch(sessionKey, () => { open.value = false; error.value = ''; sending.value = '' })
function locate(pointId: string) {
  open.value = false
  void router.push({ name: 'P17', query: { pointId } })
}
async function triage(alert: components['schemas']['MonitoringAlert']) {
  sending.value = alert.alertId
  error.value = ''
  try {
    const result = await api.json<components['schemas']['EmergencyEvent']>('/emergency/events', {
      method: 'POST', body: { mode: 'operational', alertId: alert.alertId },
    })
    open.value = false
    await router.push({ name: 'P19', query: { mode: 'operational', eventId: result.eventId } })
  } catch (failure) {
    error.value = failure instanceof PlatformError ? failure.message : t('创建事件失败。', 'Failed to create event.')
  } finally {
    sending.value = ''
  }
}
</script>

<template>
  <ElPopover v-model:visible="open" trigger="click" placement="bottom-end" :width="360" @show="monitoring.refresh">
    <template #reference>
      <ElBadge :value="alerts.length" :hidden="!alerts.length" :max="99" class="monitoring-bell-count">
        <ElButton circle size="small" data-testid="monitoring-bell" :data-count="alerts.length"
          :data-connected="connected" :aria-label="t('告警通知', 'Alert notifications')">
          <Bell :size="16" aria-hidden="true" />
        </ElButton>
      </ElBadge>
    </template>
    <section class="monitoring-bell-list" :aria-label="t('活动告警', 'Active alerts')">
      <strong>{{ t('活动告警', 'Active alerts') }}</strong>
      <ElAlert v-if="error" type="error" :title="error" :closable="false" />
      <p v-if="!alerts.length">{{ t('暂无活动告警。', 'No active alerts.') }}</p>
      <small v-if="!connected" role="status">{{ t('告警推送正在重连。', 'Reconnecting to live alerts.') }}</small>
      <article v-for="alert in alerts" :key="alert.alertId" :data-testid="'monitoring-alert-' + alert.pointId">
        <div>
          <ElTag size="small" effect="plain" :type="alert.severity === 'notice' ? 'info' : 'danger'">{{ severity[alert.severity] }}</ElTag>
          <strong>{{ alert.pointId }} · {{ alert.ruleName }}</strong>
        </div>
        <small>{{ alert.value ?? '' }} {{ alert.unit ?? '' }}</small>
        <div>
          <ElButton size="small" @click="locate(String(alert.pointId))">{{ t('定位测点', 'Locate point') }}</ElButton>
          <ElButton v-if="mayTriage" size="small" type="primary" :loading="sending === alert.alertId" @click="triage(alert)">
            {{ t('转研判事件', 'Create triage event') }}
          </ElButton>
        </div>
      </article>
    </section>
  </ElPopover>
</template>

<style scoped>
.monitoring-bell-count { flex: 0 0 auto; margin-inline: 4px; }
.monitoring-bell-list { display: grid; gap: .6rem; max-height: min(65vh, 420px); overflow: auto; padding: .25rem; }
.monitoring-bell-list article { display: grid; gap: .3rem; padding-top: .55rem; border-top: 1px solid var(--el-border-color); }
.monitoring-bell-list article strong { margin-inline-start: .35rem; }
</style>
