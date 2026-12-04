import { strFromU8, unzipSync } from 'fflate'

const maxBundleBytes = 128 * 1024 * 1024
const maxAssetBytes = 64 * 1024 * 1024
const maxFiles = 128
const identifier = /^[A-Za-z0-9][A-Za-z0-9._~-]*$/
const filePath = /^(?:[A-Za-z0-9_-][A-Za-z0-9._-]*\/)*[A-Za-z0-9_-][A-Za-z0-9._-]*$/
const mediaType = /^[a-z0-9!#$&^_.+-]+\/[a-z0-9!#$&^_.+-]+$/i
const sha256 = /^[a-f0-9]{64}$/

export type BundleAsset = {
  assetId: string
  version: string
  path: string
  mediaType: string
  content: Blob
}

type BundleEntry = Omit<BundleAsset, 'content'> & { sha256: string; bindProject?: true }

function isBundleEntry(value: unknown): value is BundleEntry {
  const item = value as BundleEntry | null
  return !!item && typeof item === 'object' && [item.assetId, item.version].every(id => typeof id === 'string' && identifier.test(id))
    && typeof item.path === 'string' && item.path !== 'assets.json' && filePath.test(item.path)
    && typeof item.mediaType === 'string' && mediaType.test(item.mediaType)
    && typeof item.sha256 === 'string' && sha256.test(item.sha256)
    && (item.bindProject === undefined || (item.bindProject === true && item.mediaType === 'application/json'))
}

export async function readAssetBundle(archive: File, projectId: string): Promise<BundleAsset[]> {
  if (!projectId || archive.size > maxBundleBytes) throw new Error('BUNDLE_SIZE')
  let size = 0
  let count = 0
  const contents = unzipSync(new Uint8Array(await archive.arrayBuffer()), {
    filter: entry => {
      if (entry.name.endsWith('/')) return false
      size += entry.originalSize
      count += 1
      if (size > maxBundleBytes || entry.originalSize > maxAssetBytes || count > maxFiles + 1) throw new Error('BUNDLE_SIZE')
      if (!filePath.test(entry.name)) throw new Error('BUNDLE_INVALID')
      return true
    },
  })
  const list = contents['assets.json']
  if (!list || list.length > 1024 * 1024) throw new Error('BUNDLE_INVALID')
  const manifest = JSON.parse(strFromU8(list)) as { schemaVersion?: number; assets?: unknown[] } | null
  if (manifest?.schemaVersion !== 1 || !Array.isArray(manifest.assets) || !manifest.assets.length
    || manifest.assets.length > maxFiles || !manifest.assets.every(isBundleEntry)) throw new Error('BUNDLE_INVALID')

  const keys = new Set<string>()
  const assets: BundleAsset[] = []
  for (const { assetId, version, path, mediaType: type, sha256: expected, bindProject } of manifest.assets) {
    const key = JSON.stringify([assetId, version])
    if (keys.has(key) || !Object.hasOwn(contents, path)) throw new Error('BUNDLE_INVALID')
    keys.add(key)
    const data = contents[path]!
    const body = new Blob([new Uint8Array(data)], { type })
    const hash = await crypto.subtle.digest('SHA-256', await body.arrayBuffer())
    const digest = Array.from(new Uint8Array(hash), value => value.toString(16).padStart(2, '0')).join('')
    if (digest !== expected) throw new Error('BUNDLE_DIGEST')
    let content = body
    if (bindProject) {
      const document = JSON.parse(await body.text())
      if (!document || document.projectId !== '${projectId}') throw new Error('BUNDLE_INVALID')
      content = new Blob([JSON.stringify({ ...document, projectId })], { type })
    }
    assets.push({ assetId, version, path, mediaType: type, content })
  }
  return assets
}

