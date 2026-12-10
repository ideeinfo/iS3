import type { ColorRule, ModelTransformOverride } from './modelNormalization'
import type { ProjectSetup } from '../../stores/projectSetup'

export type FacilityReplayBinding = { zoneId: string; pointId: string; deviceId: string; channelCode: string }

type FacilityResources = {
  id: string
  buttonZh: string
  buttonEn: string
  nameZh: string
  nameEn: string
  sourceZh: string
  sourceEn: string
  model: { assetId: string; version: string }
  replay?: { assetId: string; version: string }
  replayBindings?: FacilityReplayBinding[]
}

export type SurveyedFacility = FacilityResources & {
  anchor: { longitude: number; latitude: number; heightM: number; verticalDatum: string }
}

export type FacilityPlacementModel = { facilityId: string; model: FacilityResources['model'] }

export interface ModelLayerSpec {
  id: string
  assetId: string
  version: string
  role: 'reference' | 'interactive'
  labelZh: string
  labelEn: string
  isolateIds?: string[]
  transformOverride?: ModelTransformOverride
}

export interface SceneObjectMeta {
  id: string
  zh: string
  en: string
  testIdPrefix?: string
}

export interface SceneResultBinding {
  colorRules?: readonly ColorRule[]
  timeZone?: string
  resultId: string
  metricLabelZh: string
  metricLabelEn: string
  unit: string
  decimals: number
  showExactColor?: boolean
  objects: readonly SceneObjectMeta[]
}

export interface HomePreviewSpec {
  mode: 'raster-grid' | 'gis-metrics'
  kpiTitleZh: string
  kpiTitleEn: string
  timeSeriesAsset?: { assetId: string; version: string }
  timeSeriesLabelZh?: string
  timeSeriesLabelEn?: string
  timeSeriesUnit?: string
  timeSeriesScale?: number
}

export interface RegistrationSpec {
  primaryAssetId: string
  primaryVersion?: string
  isolateIds?: string[]
  labelZh: string
  labelEn: string
  supportsBuiltinJob: boolean
  supportsCompositePreview?: boolean
  checkPoints?: readonly RegistrationCheckPoint[]
}

export type RegistrationCoordinates = readonly [number, number, number]

export interface RegistrationCheckPoint {
  id: string
  target: RegistrationCoordinates
  before: RegistrationCoordinates
  after: RegistrationCoordinates
  toleranceM: number
}

export interface GisPlacement {
  offsetM?: [number, number]
  rotationDeg?: number
}

export interface SceneProfile {
  caseId: string
  studioMode: 'cesium-flood-gate' | 'composite-model-studio' | 'cesium-layer-studio'
  sceneTitleZh: string
  sceneTitleEn: string
  cockpitHintZh: string
  cockpitHintEn: string
  registration: RegistrationSpec
  modelLayers: readonly ModelLayerSpec[]
  resultBindings?: readonly SceneResultBinding[]
  resultBinding?: SceneResultBinding
  colorRules: readonly ColorRule[]
  homePreview: HomePreviewSpec
  cameraDirection?: [number, number, number]
  gisPlacement?: GisPlacement
  surveyedFacility?: SurveyedFacility
  facilityPlacementModels?: readonly FacilityPlacementModel[]
}

export function findResultBinding(profile: SceneProfile | undefined, resultId: string | undefined) {
  if (!profile || !resultId) return undefined
  return profile.resultBindings?.find(binding => binding.resultId === resultId)
    ?? (profile.resultBinding?.resultId === resultId ? profile.resultBinding : undefined)
}

const DEFAULT_FALLBACK_PROFILE: Omit<SceneProfile, 'caseId'> = {
  studioMode: 'composite-model-studio',
  sceneTitleZh: '通用工程三维场景',
  sceneTitleEn: 'Generic 3D Engineering Scene',
  cockpitHintZh: '多图层模型已自动归一化至统一坐标系。',
  cockpitHintEn: 'Model layers are automatically normalized to a unified coordinate system.',
  registration: {
    primaryAssetId: '',
    labelZh: '工程三维模型',
    labelEn: 'Engineering 3D model',
    supportsBuiltinJob: true,
  },
  modelLayers: [],
  colorRules: [],
  homePreview: {
    mode: 'gis-metrics',
    kpiTitleZh: '空间基准',
    kpiTitleEn: 'Spatial reference',
  },
}

export function projectSceneProfile(project: { setup?: ProjectSetup; activeProject?: { caseId: string } }): SceneProfile {
  const profile = project.setup?.profile ?? { ...DEFAULT_FALLBACK_PROFILE, caseId: project.activeProject?.caseId ?? '' }
  const modelLayers = profile.modelLayers.filter(layer => typeof layer.version === 'string' && layer.version.trim())
  const registration = { ...profile.registration }
  if (!registration.primaryVersion) {
    const versions = new Set(modelLayers.filter(layer => layer.assetId === registration.primaryAssetId).map(layer => layer.version))
    if (versions.size === 1) registration.primaryVersion = versions.values().next().value
  }
  return { ...profile, modelLayers, registration }
}

export function registrationLayers(registration: RegistrationSpec): ModelLayerSpec[] {
  if (!registration.primaryAssetId || !registration.primaryVersion) return []
  return [{
    id: 'registration', assetId: registration.primaryAssetId, version: registration.primaryVersion,
    role: 'interactive', labelZh: registration.labelZh, labelEn: registration.labelEn, isolateIds: registration.isolateIds,
  }]
}

export type ProjectModel = ModelLayerSpec & {
  source: 'scene' | 'registration' | 'facility'
  facilityId?: string
}

export function projectModelCatalog(profile: SceneProfile): ProjectModel[] {
  const models: ProjectModel[] = profile.modelLayers.map(layer => ({ ...layer, source: 'scene' }))
  for (const layer of registrationLayers(profile.registration)) {
    if (!models.some(item => item.assetId === layer.assetId && item.version === layer.version)) {
      models.push({ ...layer, source: 'registration' })
    }
  }
  const facility = profile.surveyedFacility
  const placementModels = new Map<string, FacilityPlacementModel['model']>()
  if (facility?.model.assetId && facility.model.version) {
    placementModels.set(facility.id, facility.model)
  }
  for (const link of profile.facilityPlacementModels ?? []) placementModels.set(link.facilityId, link.model)
  for (const [facilityId, model] of placementModels) {
    const surveyed = facility?.id === facilityId ? facility : undefined
    models.push({ id: 'facility:' + facilityId, ...model, role: 'interactive', source: 'facility', facilityId,
      labelZh: surveyed?.buttonZh || surveyed?.nameZh || facilityId, labelEn: surveyed?.buttonEn || surveyed?.nameEn || facilityId })
  }
  return models
}
