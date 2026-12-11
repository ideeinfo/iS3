import type { components } from '../../generated/platform.openapi'

type Entry = components['schemas']['SceneVersionEntry']
export type SpatialSceneRef = Pick<Entry, 'sceneId' | 'version'>

export function activeSpatialScene(entries: Entry[], legacy?: SpatialSceneRef) {
  const published = entries.filter(entry => entry.state === 'published')
  const spatial = published.filter(entry => entry.sceneMode === 'spatial-layers')
  const active = spatial.filter(entry => entry.publicationSequence != null)
    .sort((left, right) => (right.publicationSequence ?? 0) - (left.publicationSequence ?? 0))[0]
  return active ?? (legacy ? published.find(entry => String(entry.sceneId) === String(legacy.sceneId)
    && String(entry.version) === String(legacy.version)) : undefined) ?? spatial.at(-1)
}
