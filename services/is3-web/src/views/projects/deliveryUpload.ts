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
export async function uploadDeliveryFile(api: PlatformClient, file: DeliveryFile, signal: AbortSignal) {
  const { ref, contents, name, meta } = file
  if (contents.size <= 2 * chunkSize) return api.uploadAsset(ref, contents, {
    scope:'project', mediaType:meta.mediaType, fileName:name, signal,
  })
  const existing = await api.json<CatalogAsset[]>('/open/assets', { signal })
  const saved = existing.find(item => String(item.assetId) === String(ref.assetId) && item.version === ref.version && !item.deletedAt)
  if (saved) return saved

  const session = await api.json<Session>('/assets/upload-sessions', {
    method:'POST', signal, body:{ ...ref, kind:'generic', scope:'project', chunkSize, entryPath:name,
      files:[{ logicalPath:name, byteSize:contents.size, mediaType:meta.mediaType }] },
  })
  const { sessionId } = session
  const { fileKey, totalChunks } = session.files[0]
  try {
    for (let chunkIndex = 0; chunkIndex < totalChunks; chunkIndex++) {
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
          const status = error instanceof Error && 'status' in error ? error.status : undefined
          const temporary = error instanceof TypeError || [502,503,504].some(code => status === code)
          if (signal.aborted || !temporary || attempt >= 2) throw error
          await new Promise(resolve => setTimeout(resolve, 500 * 2 ** attempt))
        }
      }
    }
    const committed = await api.json<Session>('/assets/upload-sessions/{sessionId}/commit', {
      method:'POST', params:{ sessionId }, signal,
    })
    return committed.asset
  } catch (error) {
    if (!signal.aborted) {
      await api.json('/assets/upload-sessions/{sessionId}', { method:'DELETE', params:{ sessionId }, signal }).catch(() => undefined)
    }
    throw error
  }
}
