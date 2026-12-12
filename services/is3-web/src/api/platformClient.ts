import { SceneAssetCache } from './sceneAssetCache'
import type { components, paths } from '../generated/platform.openapi'

type PlatformPath = Extract<keyof paths, string>
type Params = Record<string, string | number | boolean | null | undefined>

export interface PlatformTrace {
  method: string
  path: string
  status: number
  serverTime: string | null
  durationMs: number
  demoClock?: string
  idempotencyKey?: string
  runId?: string
}

interface RequestOptions {
  method?: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE'
  params?: Params
  query?: Params
  body?: unknown
  binary?: Blob
  headers?: Record<string, string>
  idempotencyKey?: string
  signal?: AbortSignal
  range?: string
  representation?: 'scene-model' | 'ascii-grid' | 'scene-file'
  ifNoneMatch?: string
}

export class PlatformError extends Error {
  constructor(readonly status: number, readonly code: string, message: string, readonly fields: string[] = [],
              readonly details?: unknown) {
    super(message)
    this.name = 'PlatformError'
  }
}

export class PlatformClient {
  private readonly sceneAssets = new SceneAssetCache()

  clearSceneAssets() {
    this.sceneAssets.clear()
  }

  constructor(private readonly session: () => { bearer?: string; demoClock?: string; context?: string },
              private readonly onTrace?: (trace: PlatformTrace) => void,
              private readonly onAuthContextError?: () => void) {}

  async json<T>(route: PlatformPath, options: RequestOptions = {}): Promise<T> {
    const { response, trace, context } = await this.send(route, options)
    if (response.status === 204) {
      this.onTrace?.(trace)
      return undefined as T
    }
    const json = await response.json() as T
    this.checkContext(context)
    if (json && typeof json === 'object' && 'runId' in json && typeof json.runId === 'string') trace.runId = json.runId
    this.onTrace?.(trace)
    return json
  }

  async readFile(file: Pick<components['schemas']['FileMeta'], 'assetId' | 'version'>,
                 signal?: AbortSignal, range?: string, representation?: RequestOptions['representation']): Promise<Response> {
    const fetchCurrent = async (ifNoneMatch?: string) => {
      const { response, trace } = await this.send('/assets/{assetId}/versions/{version}/content', {
        params: { assetId: file.assetId, version: file.version }, signal, range, representation, ifNoneMatch,
      })
      this.onTrace?.(trace)
      return response
    }
    const session = this.sessionContext()
    if (!representation || !session || range !== undefined) return fetchCurrent()
    const key = JSON.stringify([session, String(file.assetId), String(file.version), representation])
    return this.sceneAssets.read(key, signal, fetchCurrent)
  }

  async blob(route: PlatformPath, options: RequestOptions = {}): Promise<Blob> {
    const { response, trace, context } = await this.send(route, options)
    const data = await response.blob()
    this.checkContext(context)
    this.onTrace?.(trace)
    return data
  }

  async subscribe(route: PlatformPath, signal: AbortSignal, onEvent: (name: string) => void): Promise<void> {
    return this.events(route, { signal }, name => onEvent(name))
  }

  async events(route: PlatformPath, options: RequestOptions, onEvent: (name: string, data: unknown) => void): Promise<void> {
    const { response, trace, context } = await this.send(route, {
      ...options, headers: { ...options.headers, Accept: 'text/event-stream' },
    })
    this.onTrace?.(trace)
    const reader = response.body?.pipeThrough(new TextDecoderStream()).getReader()
    if (!reader) throw new Error('流式接口没有返回数据通道。')
    let pending = ''
    try {
      while (!options.signal?.aborted) {
        const { done, value } = await reader.read()
        if (done) return
        this.checkContext(context)
        const frames = (pending + value).split(/\r?\n\r?\n/)
        pending = frames.pop() ?? ''
        if (pending.length > 512 * 1024) throw new Error('流式事件超过允许大小。')
        for (const frame of frames) {
          const rows = frame.split(/\r?\n/)
          const event = rows.find(line => line.startsWith('event:'))
          if (!event) continue
          const data = rows.filter(line => line.startsWith('data:')).map(line => line.slice(5).replace(/^ /, '')).join('\n')
          let parsed: unknown = data
          try { parsed = JSON.parse(data) } catch { /* SSE 同样允许直接发送文本。 */ }
          onEvent(event.slice(6).trim(), parsed)
        }
      }
    } finally {
      await reader.cancel().catch(() => {})
      reader.releaseLock()
    }
  }

  assetUrl(file: Pick<components['schemas']['FileMeta'], 'assetId' | 'version'>): string {
    return this.path('/assets/{assetId}/versions/{version}/content', { assetId: file.assetId, version: file.version })
  }

  bundleEntryUrl(file: Pick<components['schemas']['FileMeta'], 'assetId' | 'version'>, fileKey: string): string {
    return this.path('/assets/{assetId}/versions/{version}/entries/{fileKey}', {
      assetId: file.assetId, version: file.version, fileKey,
    })
  }

  sessionContext(): string | undefined {
    return this.session().context
  }

  authorization(): string | undefined {
    const { bearer } = this.session()
    return bearer ? `Bearer ${bearer}` : undefined
  }

  putFile<T>(params: { batchId: string; assetId: string; version: string }, file: Blob, signal?: AbortSignal): Promise<T> {
    return this.json<T>('/offline/imports/{batchId}/files/{assetId}/versions/{version}', {
      method: 'PUT', params, binary: file, signal,
    })
  }

  uploadAsset(params: { assetId: string; version: string }, file: Blob,
              options?: { mediaType?: string; scope?: 'shared' | 'project' | 'private'; fileName?: string; signal?: AbortSignal }) {
    return this.json<components['schemas']['CatalogAsset']>('/assets/{assetId}/versions/{version}', {
      method: 'PUT',
      params,
      query: { mediaType: options?.mediaType, scope: options?.scope, fileName: options?.fileName },
      binary: file,
      signal: options?.signal,
    })
  }

  private async send(route: PlatformPath, options: RequestOptions) {
    const path = this.path(route, options.params)
    const query = new URLSearchParams()
    for (const [name, value] of Object.entries(options.query ?? {})) {
      if (value !== null && value !== undefined) query.set(name, String(value))
    }
    const url = query.size ? `${path}?${query}` : path
    const method = options.method ?? 'GET'
    const headers: Record<string, string> = {}
    const authorization = this.authorization()
    const { demoClock, context } = this.session()
    if (authorization) headers.Authorization = authorization
    if (context && !route.startsWith('/auth/')) headers['X-IS3-Session-Context'] = context
    if (options.representation === 'ascii-grid') headers.Accept = 'text/plain, application/octet-stream, application/json;q=0.5'
    if (options.representation === 'scene-model') headers.Accept = 'model/gltf-binary, application/octet-stream;q=0.8'
    if (options.ifNoneMatch) headers['If-None-Match'] = options.ifNoneMatch
    if (options.range) headers.Range = options.range
    if (demoClock) headers['X-Demo-Clock'] = demoClock
    if (options.idempotencyKey) headers['Idempotency-Key'] = options.idempotencyKey
    if (options.headers) Object.assign(headers, options.headers)
    if (options.binary) headers['Content-Type'] = 'application/octet-stream'
    else if (options.body !== undefined) headers['Content-Type'] = 'application/json'
    const started = performance.now()
    const response = await fetch(url, { method, headers, body: options.binary ?? JSON.stringify(options.body), signal: options.signal,
      redirect: 'error', credentials: 'same-origin' })
    this.checkContext(context)
    const trace: PlatformTrace = { method, path, status: response.status, idempotencyKey: options.idempotencyKey,
      serverTime: response.headers.get('Date'), durationMs: Math.round(performance.now() - started), demoClock }
    if (!response.ok && !(response.status === 304 && options.ifNoneMatch)) {
      const error = await response.json().catch(() => undefined) as (components['schemas']['Error'] & { details?: unknown }) | undefined
      this.onTrace?.(trace)
      this.checkContext(context)
      if (response.status === 401 || response.status === 409 && error?.code === 'STALE_CONTEXT') this.onAuthContextError?.()
      throw new PlatformError(response.status, error?.code ?? 'HTTP_ERROR', error?.message ?? response.statusText, error?.fields, error?.details)
    }
    return { response, trace, context }
  }

  private checkContext(sent?: string) {
    if (sent && sent !== this.sessionContext()) {
      throw new PlatformError(409, 'STALE_CONTEXT', '会话上下文已变更，请重新确认后再操作。')
    }
  }

  private path(route: PlatformPath, params: Params = {}): string {
    return '/api/v1' + route.replace(/\{(\w+)\}/g, (_, key: string) => {
      const value = params[key]
      if (value === null || value === undefined || value === '') throw new Error(`Missing route parameter ${key}`)
      return encodeURIComponent(String(value))
    })
  }
}
