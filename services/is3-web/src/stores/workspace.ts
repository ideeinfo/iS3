import { computed, ref, shallowRef, watch } from 'vue'
import { defineStore } from 'pinia'
import type { components } from '../generated/platform.openapi'
import { PlatformClient, PlatformError } from '../api/platformClient'
import { useAuthStore } from './auth'
import { checkProjectSetup, effectiveSetup, type ProjectSetup } from './projectSetup'

export type Locale = 'zh-CN' | 'en-US'
export type Theme = 'dark' | 'light'
type ProjectItem = components['schemas']['ProjectSummary']

export const useWorkspaceStore = defineStore('workspace', () => {
  const auth = useAuthStore()
  const api = new PlatformClient(() => ({ context: auth.sessionContext }), undefined, auth.refreshSession)
  const locale = ref<Locale>(localStorage.getItem('is3.locale') === 'en-US' ? 'en-US' : 'zh-CN')
  const theme = ref<Theme>(localStorage.getItem('is3.theme') === 'dark' ? 'dark' : 'light')
  const projects = shallowRef<ProjectItem[]>([])
  const projectsLoading = ref(false)
  const projectsFailed = ref(false)
  const currentProjectId = computed(() => auth.session?.projectId ?? '')
  const activeProject = computed(() => projects.value.find(project => String(project.projectId) === String(currentProjectId.value)))
  const setupDocument = shallowRef<ProjectSetup>()
  const setup = computed(() => setupDocument.value ? effectiveSetup(setupDocument.value) : undefined)
  const setupState = shallowRef<components['schemas']['SetupState']>()
  const setupLoading = ref(false)
  const setupError = ref(false)
  const resolvedContext = ref('')
  const setupReady = computed(() => !!auth.sessionContext && resolvedContext.value === auth.sessionContext)
  let setupRequest: AbortController | undefined
  const projectName = computed(() => {
    const entry = activeProject.value
    return (locale.value === 'zh-CN' ? entry?.name : entry?.nameEn) ?? currentProjectId.value
  })
  const site = computed(() => auth.session?.siteMode ?? 'fixed')
  let request: AbortController | undefined

  watch(locale, value => {
    document.documentElement.lang = value
    localStorage.setItem('is3.locale', value)
  }, { immediate: true })
  watch(theme, value => {
    document.documentElement.classList.toggle('dark', value === 'dark')
    document.documentElement.dataset.theme = value
    localStorage.setItem('is3.theme', value)
  }, { immediate: true })

  async function loadProjects() {
    request?.abort()
    const controller = new AbortController()
    request = controller
    projectsLoading.value = true
    projectsFailed.value = false
    try {
      const response = await api.json<{ items: ProjectItem[] }>('/projects', { signal: controller.signal })
      if (!controller.signal.aborted) projects.value = response.items
    } catch {
      if (!controller.signal.aborted) projectsFailed.value = true
    } finally {
      if (!controller.signal.aborted) projectsLoading.value = false
    }
  }

  watch(() => auth.session?.accountId, () => { projects.value = [] }, { flush: 'sync' })
  async function reloadSetup() {
    setupRequest?.abort()
    const controller = new AbortController()
    setupRequest = controller
    setupError.value = false
    if (!currentProjectId.value) {
      setupLoading.value = false
      return
    }
    setupLoading.value = true
    try {
      const state = await api.json<components['schemas']['SetupState']>('/project-setup', { signal: controller.signal })
      if (controller.signal.aborted) return
      setupState.value = state
      if (!state.canReadDocument || !state.currentVersion) {
        setupDocument.value = undefined
        return
      }
      const configuration = await api.json<unknown>('/project-setup/revisions/{version}', {
        params: { version: state.currentVersion }, signal: controller.signal,
      })
      const next = checkProjectSetup(configuration)
      if (!controller.signal.aborted) setupDocument.value = next
    } catch (failure) {
      if (!controller.signal.aborted) {
        setupDocument.value = undefined
        setupError.value = !(failure instanceof PlatformError && failure.status === 404)
      }
    } finally {
      if (!controller.signal.aborted) {
        setupLoading.value = false
        resolvedContext.value = auth.sessionContext ?? ''
      }
    }
  }

  watch(() => auth.sessionContext, () => {
    resolvedContext.value = ''
    setupState.value = undefined
    setupDocument.value = undefined
    void reloadSetup()
  }, { immediate: true, flush: 'sync' })
  watch(() => auth.sessionContext, () => {
    if (auth.session) void loadProjects()
    else {
      request?.abort()
      projects.value = []
      projectsLoading.value = false
      projectsFailed.value = false
    }
  }, { immediate: true })

  function t(zh: string, en: string) {
    return locale.value === 'zh-CN' ? zh : en
  }

  return { locale, theme, site, currentProjectId, projects, activeProject, projectName,
    projectsLoading, projectsFailed, loadProjects, setup, setupDocument, setupState, setupReady, setupLoading, setupError, reloadSetup, t }
})
