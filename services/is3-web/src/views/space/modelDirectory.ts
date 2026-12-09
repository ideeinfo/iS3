import type { components } from '../../generated/platform.openapi'
import type { SpatialRegionBinding } from '../../stores/projectSetup'
import { assetLabel, type FileMeta } from '../projects/projectCatalog'
import { projectModelCatalog, type ModelLayerSpec, type ProjectModel, type SceneProfile } from '../scenes/sceneProfiles'

type AssetRef = Pick<ModelLayerSpec, 'assetId' | 'version'>
export type SelectedModel = Pick<ModelLayerSpec, 'assetId' | 'version' | 'labelZh' | 'labelEn'>
export type DirectoryModel = Omit<ProjectModel, 'source'> & {
  source: ProjectModel['source'] | 'job' | 'registry'
  registered: boolean
  facilities: string[]
  regions: string[]
  fileName?: string
}

export const versionKey = (ref: AssetRef) => JSON.stringify([ref.assetId, ref.version])

function isPlacementModel(file: FileMeta) {
  const type = (file.mediaType ?? '').split(';', 1)[0].trim().toLowerCase()
  return ['model/gltf-binary', 'model/gltf+json', 'model/fbx', 'application/vnd.autodesk.fbx'].includes(type)
    || /\.(glb|gltf|fbx)$/i.test(file.fileName ?? '')
}

export function modelDirectory(profile: SceneProfile, files: FileMeta[], jobs: components['schemas']['ModelJobSummary'][],
  regions: Pick<SpatialRegionBinding, 'objectId' | 'model'>[] = []) {
  const registered = new Map(files.filter(isPlacementModel).map(file => [versionKey(file), file]))
  const entries: DirectoryModel[] = []
  const byVersion = new Map<string, DirectoryModel[]>()
  function add(model: Omit<DirectoryModel, 'registered' | 'facilities' | 'regions'>) {
    const key = versionKey(model)
    const file = registered.get(key)
    const entry: DirectoryModel = { ...model, registered: !!file, fileName: file?.fileName, facilities: [], regions: [] }
    entries.push(entry)
    byVersion.set(key, [...(byVersion.get(key) ?? []), entry])
  }
  const configured = projectModelCatalog(profile)
  for (const layer of configured.filter(row => row.source !== 'facility')) add(layer)
  for (const model of configured) {
    if (!model.facilityId) continue
    const key = versionKey(model)
    if (!byVersion.has(key)) {
      const file = registered.get(key)
      const label = file ? assetLabel(file) : model.assetId
      const surveyed = profile.surveyedFacility
      const original = surveyed && versionKey(surveyed.model) === key
      add({ ...model, id: 'asset:' + key,
        labelZh: original ? surveyed.buttonZh || surveyed.nameZh : label,
        labelEn: original ? surveyed.buttonEn || surveyed.nameEn : label })
    }
    for (const entry of byVersion.get(key)!) entry.facilities.push(model.facilityId)
  }
  for (const job of jobs) {
    const output = job.outputAsset
    if (output && !byVersion.has(versionKey(output))) {
      add({ ...output, id: 'asset:' + versionKey(output), role: 'interactive', source: 'job',
        labelZh: job.modelId, labelEn: job.modelId })
    }
  }
  for (const [key, file] of registered) {
    if (!byVersion.has(key)) {
      const label = assetLabel(file)
      add({ assetId: file.assetId, version: file.version, id: 'asset:' + key, role: 'interactive', source: 'registry',
        labelZh: label, labelEn: label })
    }
  }
  for (const { objectId, model } of regions) {
    const key = versionKey(model)
    if (!byVersion.has(key)) {
      add({ ...model, id: 'asset:' + key, role: 'interactive', source: 'registry',
        labelZh: model.assetId, labelEn: model.assetId })
    }
    for (const entry of byVersion.get(key)!) entry.regions.push(objectId)
  }
  return entries
}
