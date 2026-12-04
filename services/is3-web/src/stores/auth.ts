import { defineStore } from 'pinia'
import { computed, onScopeDispose, ref, shallowRef } from 'vue'
import { PlatformClient, PlatformError } from '../api/platformClient'
import type { components } from '../generated/platform.openapi'

type AuthSession = components['schemas']['AuthSession']
type AuthLogin = components['schemas']['AuthLoginRequest']
export type SiteMode = AuthSession['siteMode']
export type Role = AuthSession['role']

interface TestAccount {
  username: string
  displayName: string
  role: string
}

interface LoginOptions {
  testAccounts: TestAccount[]
  ssoEnabled: boolean
}

const noOptions: LoginOptions = { testAccounts: [], ssoEnabled: false }
const api = new PlatformClient(() => ({}))

function readTestOptions(details: unknown): LoginOptions {
  if (!details || typeof details !== 'object') return noOptions
  const options = details as Partial<LoginOptions>
  return { testAccounts: Array.isArray(options.testAccounts) ? options.testAccounts : [],
    ssoEnabled: options.ssoEnabled === true }
}

export const useAuthStore = defineStore('auth', () => {
  const session = shallowRef<AuthSession | null>(null)
  const loginOptions = shallowRef<LoginOptions>(noOptions)
  const busy = ref(false)
  const expired = ref(false)
  const sessionContext = computed(() => session.value
    ? [session.value.accountId, session.value.projectId, session.value.role].join(':')
    : '')
  const channel = typeof BroadcastChannel === 'undefined' ? undefined : new BroadcastChannel('is3-auth')
  let checked = false
  let mutationVersion = 0
  let pending: Promise<void> | undefined
  let refreshQueued = false

  onScopeDispose(() => channel?.close())
  channel?.addEventListener('message', message => {
    if (message.data === 'changed') refreshSession()
  })

  function restore(force = false): Promise<void> {
    if (pending) return force ? pending.catch(() => undefined).then(() => restore(true)) : pending
    if (checked && !force) return Promise.resolve()
    const version = mutationVersion
    pending = (async () => {
      try {
        const current = await api.json<AuthSession>('/auth/me')
        if (version !== mutationVersion) return
        session.value = current
        loginOptions.value = noOptions
        expired.value = false
      } catch (error) {
        if (version !== mutationVersion) return
        if (!(error instanceof PlatformError) || error.status !== 401) throw error
        expired.value = session.value !== null || expired.value
        session.value = null
        loginOptions.value = readTestOptions(error.details)
      } finally {
        pending = undefined
      }
      checked = true
    })()
    return pending
  }

  function refreshSession() {
    if (busy.value || pending) {
      if (!refreshQueued) {
        refreshQueued = true
        if (pending && !busy.value) void pending.catch(() => undefined).then(finishRefresh)
      }
      return
    }
    void restore(true).catch(() => { checked = false }).then(finishRefresh)
  }

  function finishRefresh() {
    if (!busy.value && refreshQueued) {
      refreshQueued = false
      refreshSession()
    }
  }

  async function login(body: AuthLogin) {
    busy.value = true
    mutationVersion += 1
    try {
      session.value = await api.json<AuthSession>('/auth/login', { method: 'POST', body })
      expired.value = false
      loginOptions.value = noOptions
      checked = true
      channel?.postMessage('changed')
    } catch (error) {
      if (body.mode === 'context' && error instanceof PlatformError && error.status === 401) refreshQueued = true
      throw error
    } finally {
      mutationVersion += 1
      busy.value = false
      finishRefresh()
    }
  }

  function switchContext(value: { role?: Role; projectId?: string }) {
    if (busy.value || !session.value) return Promise.resolve()
    return login({ mode: 'context', projectId: session.value.projectId, role: session.value.role, ...value })
  }

  async function logout() {
    if (busy.value) return
    busy.value = true
    mutationVersion += 1
    try {
      await api.json<void>('/auth/logout', { method: 'POST' })
      session.value = null
      expired.value = false
      checked = false
      channel?.postMessage('changed')
    } finally {
      mutationVersion += 1
      busy.value = false
      finishRefresh()
    }
  }

  return { session, sessionContext, loginOptions, busy, expired, restore, login, logout, switchContext, refreshSession }
})
