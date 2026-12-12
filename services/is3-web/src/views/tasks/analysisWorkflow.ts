import { onBeforeUnmount, ref } from 'vue'
import { frameObservation } from '../iot/frameObservation'
import { PlatformError } from '../../api/platformClient'
import type { components, operations } from '../../generated/platform.openapi'
import { useWorkbench } from '../../workbench/context'
import type { RunPlan } from '../../stores/projectSetup'

export type Run = components['schemas']['RunRequest']
export type State = components['schemas']['RunState']
export type Manifest = components['schemas']['Manifest']
export type Event = components['schemas']['Event']
export type Sample = components['schemas']['Sample']
export type Scene = components['schemas']['Scene']
export type Observation = components['schemas']['Observation']
export type Replay = operations['replayRun']['responses'][200]['content']['application/json']


type SampleQuery = { simulationTime: string; objectId: string; gridVersion: string; row?: number; col?: number; node?: number }

export function useAnalysisWorkflow() {
  const controls = useWorkbench()
  const { api, t } = controls
  const busy = ref(false)
  const error = ref('')
  const lifetime = new AbortController()
  const signal = lifetime.signal
  onBeforeUnmount(() => lifetime.abort())

  function explain(failure: unknown) {
    if (!(failure instanceof PlatformError)) return t('未能完成操作，请检查连接后重试。', 'The action did not finish. Check the connection and retry.')
    const messages: Record<number, [string, string]> = {
      401: ['请重新登录。', 'Sign in again.'],
      403: ['当前岗位或项目范围不允许该操作。', 'Your role or project scope does not allow this action.'],
      404: ['未找到该运行或已接收成果。', 'No matching run or collected result was found.'],
      409: ['当前运行记录发生冲突，请刷新后重试。', 'The run state conflicts. Refresh and retry.'],
      422: ['所选运行缺少资料，或采样条件不符。', 'Inputs are missing or the sample selection does not match the result.'],
      503: ['后端依赖暂不可用，请稍后重试。', 'A backend dependency is temporarily unavailable. Retry later.'],
    }
    return t(...(messages[failure.status] ?? ['未能完成请求。', 'The request did not complete.']))
  }

  async function perform(action: () => Promise<void>) {
    if (busy.value) return
    error.value = ''
    busy.value = true
    try { await action() }
    catch (failure) { if (!signal.aborted) error.value = explain(failure) }
    finally { busy.value = false }
  }

  function getRun(runId: string) {
    return api.json<State>('/runs/{runId}', { params: { runId }, signal })
  }
  function manifest(resultId: string) {
    return api.json<Manifest>('/results/{resultId}/manifest', { params: { resultId }, signal })
  }
  function sample(resultId: string, query: SampleQuery) {
    return api.json<Sample>('/results/{resultId}/values', { params: { resultId }, query, signal })
  }
  function replay(runId: string) {
    return api.json<Replay>('/runs/{runId}/replay', { params: { runId }, signal })
  }
  function observation(pointId: string, range: readonly string[]) {
    return api.json<Observation[]>('/observations', { query: { pointId, from: range[0], to: range[range.length-1] }, signal })
  }
  async function start(config: RunPlan) {
    try { return await getRun(config.body.runId) }
    catch (failure) { if (!(failure instanceof PlatformError) || failure.status !== 404) throw failure }
    try {
      await api.json('/events', { method: 'POST', body: config.event, idempotencyKey: config.event.eventId + '-v1', signal })
    } catch (failure) {
      if (!(failure instanceof PlatformError) || failure.code !== 'VERSION_CONFLICT') throw failure
    }
    return api.json<State>('/runs', { method: 'POST', body: config.body, idempotencyKey: config.key, signal })
  }
  async function finish(initial: State, onUpdate: (state: State) => void) {
    let current = initial
    for (let attempt = 0; attempt < 45 && !signal.aborted; attempt++) {
      onUpdate(current)
      if (['succeeded', 'failed', 'needsInput', 'cancelled'].includes(current.compute)) return current
      await new Promise(resolve => window.setTimeout(resolve, 300))
      if (!signal.aborted) current = await getRun(current.runId)
    }
    return current
  }
  function collect(state: State, resultId: string) {
    if (state.ingest === 'ready') return Promise.resolve(state)
    return api.json<State>('/runs/{runId}/collect', { method: 'POST', params: { runId: state.runId },
      body: { resultId }, idempotencyKey: state.ingest === 'failed' ? crypto.randomUUID() : 'Collect-' + state.runId, signal })
  }

  return { ...controls, busy, error, signal, perform, explain, start, finish, getRun, collect, replay, manifest, sample, observation }
}

export function observed(series: Observation[], frame: string) {
  const row = frameObservation(series, frame)
  return !row || row === 'ambiguous' || row.manuallyExcluded || row.quality === 'missing' ? null : row.value
}

