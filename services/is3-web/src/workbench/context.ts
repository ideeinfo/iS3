import { computed, inject, reactive, ref, watch, type InjectionKey } from 'vue'
import { storeToRefs } from 'pinia'
import { PlatformClient, type PlatformTrace } from '../api/platformClient'
import type { components, operations } from '../generated/platform.openapi'
import { useAuthStore } from '../stores/auth'
import { useWorkspaceStore } from '../stores/workspace'
import type { TrialReceipt } from '../views/iot/telemetryTrial'
import { createMonitoringFeed } from './monitoring'

export function createWorkbench() {
  const auth = useAuthStore()
  const project = useWorkspaceStore()
  const { locale, theme } = storeToRefs(project)
  const { sessionContext: sessionKey } = storeToRefs(auth)
  const clockKey = computed(() => auth.session && 'is3.demo-clock.' + JSON.stringify([auth.session.accountId, auth.session.projectId]))
  const override = ref('')
  watch(clockKey, key => {
    override.value = key ? sessionStorage.getItem(key) ?? '' : ''
    if (key && sessionStorage.getItem('is3.demo-clock')) {
      if (!override.value) {
        override.value = sessionStorage.getItem('is3.demo-clock')!
        sessionStorage.setItem(key, override.value)
      }
      sessionStorage.removeItem('is3.demo-clock')
    }
  }, { immediate: true, flush: 'sync' })
  const demoClock = computed({
    get: () => override.value || project.setupState?.dutyWorkflow?.query?.asOf
      || project.setup?.workflows?.duty?.query?.asOf
      || project.setup?.workflows?.offline?.transfer.resultManifest.files[0]?.simulationTime || '',
    set(value: string) {
      override.value = value
      if (clockKey.value) {
        if (value) sessionStorage.setItem(clockKey.value, value)
        else sessionStorage.removeItem(clockKey.value)
      }
    },
  })
  const trace = ref<PlatformTrace[]>([])
  const sampling = ref<{
    fingerprint: string
    activation: operations['activateBindings']['responses'][201]['content']['application/json']
    sample: components['schemas']['Observation']
    receipts: TrialReceipt[]
    observations: components['schemas']['Observation'][]
    verified: boolean
  }>()
  const north = reactive({
    telemetryReady: false, scenePublished: false, runId: null as string | null,
  })
  const api = new PlatformClient(() => ({ demoClock: demoClock.value, context: sessionKey.value }), entry => {
    trace.value = [entry, ...trace.value].slice(0, 80)
  }, auth.refreshSession)
  const monitoring = createMonitoringFeed(api, sessionKey)

  sessionStorage.removeItem('is3.session.r3')
  watch(sessionKey, () => { trace.value = [] }, { flush: 'sync' })
  watch([() => auth.session, () => project.setupState?.currentVersion, () => project.setupState?.generation],
    () => api.clearSceneAssets(), { flush: 'sync' })
  watch(() => [auth.session?.accountId, auth.session?.projectId] as const, ([accountId, projectId], [oldAccountId, oldProjectId]) => {
    if (accountId === oldAccountId && projectId === oldProjectId) return
    sampling.value = undefined
    north.telemetryReady = false
    north.scenePublished = false
    north.runId = null
  }, { flush: 'sync' })

  return { auth, project, locale, theme, sessionKey, bearer: sessionKey, demoClock, north, sampling, api, trace, monitoring, t: project.t }
}

export type Workbench = ReturnType<typeof createWorkbench>
export const workbenchKey: InjectionKey<Workbench> = Symbol('is3-workbench')

export function useWorkbench(): Workbench {
  const context = inject(workbenchKey)
  if (!context) throw new Error('未初始化工作台上下文')
  return context
}
