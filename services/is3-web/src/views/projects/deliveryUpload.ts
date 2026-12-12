import type { PlatformClient } from '../../api/platformClient'
import type { components } from '../../generated/platform.openapi'

type Session = components['schemas']['UploadSessionState']
type Ref = components['schemas']['AssetRef']
type CatalogAsset = components['schemas']['CatalogAsset']
export type DeliveryFile = { ref: Ref; contents: Blob; name:string; meta:components['schemas']['FileMeta'] }

export async function sha256Hex(blob: Blob) {
  const hash = await crypto.subtle.digest('SHA-256', await blob.arrayBuffer())
  return Array.from(new Uint8Array(hash), b => b.toString(16).padStart(2, '0')).join('')
}

const chunkSize = 1024 * 1024

function statusOf(error:unknown) {
  return error instanceof Error && 'status' in error && typeof error.status === 'number' ? error.status : 0
}
function temporary(error:unknown) {
  const status = statusOf(error)
  return error instanceof TypeError || status === 408 || (status >= 500 && status < 600 && status !== 501 && status !== 505)
}

// 仅保存当前标签页的上传编号，工程、身份、文件摘要任一变化都不会沿用其他进度。
function pendingUpload(key:string, value?:string) {
  try {
    if (value === undefined) return sessionStorage.getItem(key)
    if (value) sessionStorage.setItem(key, value)
    else sessionStorage.removeItem(key)
  } catch { /* 禁用浏览器存储时仍可完成本次上传。 */ }
}

async function resume(api:PlatformClient, key:string, file:DeliveryFile, signal:AbortSignal) {
  const sessionId = pendingUpload(key)
  if (!sessionId) return
  try {
    const result = await api.json<Session>('/assets/upload-sessions/{sessionId}', { params:{sessionId}, signal })
    const source = result.files[0]
    if (result.state === 'open' && Date.parse(result.expiresAt) > Date.now() &&
        String(result.assetId) === String(file.ref.assetId) && result.version === file.ref.version &&
        result.scope === 'project' && result.kind === 'generic' && result.files.length === 1 &&
        source.logicalPath === file.name && source.mediaType === file.meta.mediaType && source.byteSize === file.contents.size) return result
  } catch (error) {
    if (![404,410].includes(statusOf(error))) throw error
  }
  pendingUpload(key, '')
}

export async function uploadDeliveryFile(api: PlatformClient, file: DeliveryFile, signal: AbortSignal) {
  const { ref, contents, name, meta } = file
  if (contents.size <= 2 * chunkSize) return api.uploadAsset(ref, contents, {
    scope:'project', mediaType:meta.mediaType, fileName:name, signal,
  })
  const existing = await api.json<CatalogAsset[]>('/open/assets', { signal })
  const saved = existing.find(item => String(item.assetId) === String(ref.assetId) && item.version === ref.version && !item.deletedAt)
  const key = 'is3.delivery.' + await sha256Hex(new Blob([JSON.stringify([api.sessionContext(),ref,meta.sha256,name])]))
  if (saved) { pendingUpload(key, ''); return saved }

  const session = await resume(api,key,file,signal) ?? await api.json<Session>('/assets/upload-sessions', {
    method:'POST', signal, body:{ ...ref, kind:'generic', scope:'project', chunkSize, entryPath:name,
      files:[{ logicalPath:name, byteSize:contents.size, mediaType:meta.mediaType }] },
  })
  const { sessionId } = session
  pendingUpload(key, sessionId)
  const { fileKey, totalChunks, uploadedChunks } = session.files[0]
  try {
    for (let chunkIndex = 0; chunkIndex < totalChunks; chunkIndex++) {
      if (uploadedChunks.includes(chunkIndex)) continue
      const start = chunkIndex * session.chunkSize
      const binary = contents.slice(start, start + session.chunkSize)
      const digest = await sha256Hex(binary)
      // 只重试同一会话内按序号覆盖的分片。建会话和提交均只执行一次。
      for (let attempt = 0; ; attempt++) {
        signal.throwIfAborted()
        try {
          await api.json('/assets/upload-sessions/{sessionId}/files/{fileKey}/chunks/{chunkIndex}', {
            method:'PUT', params:{ sessionId, fileKey, chunkIndex }, headers:{ 'X-IS3-Chunk-Sha256':digest }, binary, signal,
          })
          break
        } catch (error) {
          if (signal.aborted || !temporary(error) || attempt >= 3) throw error
          await new Promise(resolve => setTimeout(resolve, 500 * 2 ** attempt))
        }
      }
    }
    const committed = await api.json<Session>('/assets/upload-sessions/{sessionId}/commit', {
      method:'POST', params:{ sessionId }, signal,
    })
    pendingUpload(key, '')
    return committed.asset
  } catch (error) {
    if (!signal.aborted && !temporary(error)) {
      pendingUpload(key, '')
      await api.json('/assets/upload-sessions/{sessionId}', { method:'DELETE', params:{ sessionId }, signal }).catch(() => undefined)
    }
    throw error
  }
}
