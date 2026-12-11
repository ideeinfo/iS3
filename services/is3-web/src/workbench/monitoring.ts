import { readonly, ref, watch, type Ref } from 'vue'
import type { PlatformClient } from '../api/platformClient'
import type { components } from '../generated/platform.openapi'

export type MonitoringAlert = components['schemas']['MonitoringAlert']

export function createMonitoringFeed(api: PlatformClient, session: Ref<string | undefined>) {
  const alerts = ref<MonitoringAlert[]>([])
  const connected = ref(false)
  let controller: AbortController | undefined
  const requests = { running: false, refreshAgain: false }

  async function refresh() {
    const current = controller
    if (!current || current.signal.aborted) return
    if (requests.running) {
      requests.refreshAgain = true
      return
    }
    requests.running = true
    try {
      const entries = await api.json<MonitoringAlert[]>('/monitoring/alerts', { signal: current.signal })
      if (!current.signal.aborted) alerts.value = entries
    } catch {
      if (!current.signal.aborted) connected.value = false
    } finally {
      if (controller === current) {
        requests.running = false
        if (requests.refreshAgain) {
          requests.refreshAgain = false
          void refresh()
        }
      }
    }
  }

  watch(session, (key, _, onCleanup) => {
    const attempt = new AbortController()
    const { signal } = attempt
    controller = attempt
    alerts.value = []
    connected.value = false
    requests.running = false
    requests.refreshAgain = false
    onCleanup(() => attempt.abort())
    if (!key) return
    void refresh()
    void (async () => {
      while (!signal.aborted) {
        try {
          await api.subscribe('/monitoring/alerts/stream', signal, name => {
            if (name === 'ready') connected.value = true
            if (name === 'ready' || name === 'changed') void refresh()
          })
        } catch {
          if (!signal.aborted) connected.value = false
        }
        if (!signal.aborted) {
          await new Promise<void>(resolve => setTimeout(resolve, 1500))
          if (!signal.aborted) void refresh()
        }
      }
    })()
  }, { immediate: true, flush: 'sync' })

  return { alerts: readonly(alerts), connected: readonly(connected), refresh }
}
