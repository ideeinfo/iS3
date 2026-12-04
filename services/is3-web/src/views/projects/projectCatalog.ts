import type { components } from '../../generated/platform.openapi'
import type { PlatformClient } from '../../api/platformClient'

export type ListedObject = components['schemas']['ListedObject']
export type FileMeta = components['schemas']['CatalogAsset']

export function assetCatalog(api: PlatformClient, signal: AbortSignal) {
  return api.json<FileMeta[]>('/open/assets', { signal })
}

export function assetLabel(asset: Pick<FileMeta, 'assetId' | 'fileName'>) {
  return asset.fileName?.trim() || String(asset.assetId)
}

export type ObjectNode = ListedObject & { children: ObjectNode[] }
export function objectTree(objects: ListedObject[]): ObjectNode[] {
  const nodes = new Map(objects.map(object => [String(object.objectId), {
    ...object, objectId: String(object.objectId), parentId: object.parentId == null ? null : String(object.parentId), children: [] as ObjectNode[],
  }]))
  const roots: ObjectNode[] = []
  for (const node of nodes.values()) {
    const parent = node.parentId && nodes.get(String(node.parentId))
    if (parent && parent !== node) parent.children.push(node)
    else roots.push(node)
  }
  return roots
}
