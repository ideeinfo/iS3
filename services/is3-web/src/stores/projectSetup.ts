import type { components, operations } from '../generated/platform.openapi'
import type { SceneProfile } from '../views/scenes/sceneProfiles'

export const setupAssetId = 'PROJECT-SETUP'
export const replayService = { serviceId: 'FILE-REPLAY', serviceVersion: '1' } as const
export const spatialService = { serviceId: 'SPATIAL-REGION-STATS', serviceVersion: '1' } as const

type AssetRef = components['schemas']['AssetRef']
type Binding = components['schemas']['UnifyIotTwinBindingRequest']

export type SpatialRegionBinding = {
  objectId: string
  model: AssetRef
  boundary: AssetRef
  footprints: AssetRef
  featureIdField: string
  terrain: AssetRef
  verticalDatum: string
  depth?: { asset: AssetRef; sampledAt: string }
  objects: { objectId: string; featureIds: string[] }[]
}

export type RunPlan = {
  label?: { zh?: string; en?: string }
  inputRoles?: (AssetRef & { role: string })[]
  outputRoles?: (AssetRef & { role: string; simulationTime?: string })[]
  outputAssets?: AssetRef[]
  key: string
  result: string
  event: components['schemas']['Event']
  body: components['schemas']['RunRequest']
}

export type ReplayPolicy = {
  thresholdM: number
  initialIndex: number
  leadMinutes: number[]
  timeZone: string
}

export type ProjectFloodSetup = {
  scene: components['schemas']['Scene']
  terrain: AssetRef
  runId: string
  resultId: string
  pointId: string
  times: string[]
  replay?: ReplayPolicy
  sampleCell?: { row: number; col: number }
  engineeringMap?: boolean
  outlines?: number[][][]
  sourceFrames?: AssetRef[]
  gridAnalysis?: components['schemas']['FloodGridSetupRequest']
  secondaryExamples?: { missing: string; complete: string }
  probes?: { e: number; n: number; inTile: boolean }[]
}

export type ProductReference = {
  key: string; registered: boolean; name: readonly [string, string]
  id?: string; version?: string; dictionary?: string; topic?: string
  field?: string; units?: string; detail?: readonly [string, string]
}

export type ProjectBindingSetup = {
  signal?: { from: string; to: string; timeZone: string; intervalMinutes: number; useObservationTimes?: boolean
    mode?: 'single'|'all'; decimals?: number }
  gatewayId?: string
  productReferences?: ProductReference[]
  trial?: {
    template: components['schemas']['Template']
    messages: components['schemas']['Raw'][]
    bindings: components['schemas']['Binding'][]
  }
  productId: string
  channel: string
  channels?: { channel: string; productId: string; productVersion: string; rules: Binding['conditionRules'] }[]
  sampledAt: string
  modelAsset: AssetRef
  rules: Binding['conditionRules']
  points: Record<string, { objectId: string; componentId: string; deviceId: string; raw: number; channel?: string; anchor?: Binding['markerCoord'] }>
}

export type OfflineWorkflow = {
  prepare: operations['prepareOffline']['requestBody']['content']['application/json']
  transfer: components['schemas']['Sync']
  sample: { objectId?: string; node?: number; gridPoint?: { row: number; col: number } }
  localResultId?: string
}
export type ProjectWorkflows = {
  duty?: components['schemas']['DutyWorkflow']
  offline?: OfflineWorkflow
  blueprint?: components['schemas']['TwinBlueprint']
  blueprintNotesEn?: Record<string,string>
}

export type ObjectDataset = {
  id: string
  labelZh: string
  labelEn: string
  asset: AssetRef
  rowsField?: string
  objectField: string
  columns: { field: string; labelZh: string; labelEn: string; unit?: string; decimals?: number }[]
}

export type GeographicBounds = [west: number, south: number, east: number, north: number]
export type ProjectSpatialExtent = {
  mode?: 'radius' | 'bounds'
  centerLon?: number
  centerLat?: number
  radiusM?: number
  bounds: GeographicBounds
  verticalDatum?: string
  elevationStatus?: 'verified' | 'pending'
  geoidOffsetM?: number | null
}
export type GeographicRegion = {
  imagery: { asset: AssetRef; bounds: GeographicBounds; minimumLevel: number; credit: string }[]
  terrain?: { asset: AssetRef; verticalDatum: string; credit: string }
}
export type ProjectGeography = {
  extent?: ProjectSpatialExtent
  scene?: AssetRef
  image?: AssetRef
  sources?: AssetRef[]
  boundaryZh?: string
  boundaryEn?: string
  globe?: AssetRef
  region?: GeographicRegion
  overview?: ProjectFloodSetup['scene']['view']
  viewpointZh?: string
  viewpointEn?: string
  attribution?: { labelZh: string; labelEn: string; url?: string }
}

export type ProjectSetup = {
  workflows?: ProjectWorkflows
  schemaVersion: 1 | 2
  capabilities?: Record<string, boolean>
  geography?: ProjectGeography
  spatialRegions?: SpatialRegionBinding[]
  services?: { serviceId: string; serviceVersion: string; nameZh?: string; nameEn?: string }[]
  profile: SceneProfile
  runs: RunPlan[]
  referencedAssets?: AssetRef[]
  registry?: { importSample?: AssetRef; templateId?: string; templateVersion?: string }
  objectDatasets?: ObjectDataset[]
  flood?: ProjectFloodSetup
  iot?: ProjectBindingSetup
  comparison?: { originalRunId: string; derivedRunId: string; node?: number; gridPoint?: { row: number; col: number }; timeZone?: string; decimals?: number; sourceDecimals?: number }
  twin?: {
    group: string; template: string; model: string; dictionary: string; telemetry: string
    result: string; kind: string; zh: string; en: string
  }
}

export class ProjectSetupFieldError extends Error {
  constructor(readonly field: string) { super(field) }
}

export function checkProjectSetup(value: unknown): ProjectSetup {
  const setup = value as ProjectSetup | null
  if (setup?.profile && (!isText(setup.profile.caseId) || setup.profile.caseId.length > 80))
    throw new ProjectSetupFieldError('profile.caseId')
  const site = setup?.profile?.surveyedFacility
  if (site !== undefined && !validFacilityAnchor(site?.anchor))
    throw new ProjectSetupFieldError('profile.surveyedFacility.anchor')
  const placementModels = setup?.profile?.facilityPlacementModels
  if (placementModels !== undefined && (!Array.isArray(placementModels)
    || placementModels.some(link => !isText(link?.facilityId) || !isAssetRef(link.model))
    || new Set(placementModels.map(link => link.facilityId)).size !== placementModels.length))
    throw new ProjectSetupFieldError('profile.facilityPlacementModels')
  if (setup?.spatialRegions !== undefined && (!Array.isArray(setup.spatialRegions)
    || setup.spatialRegions.some(region => !region || !isText(region.objectId) || !isAssetRef(region.model)
      || !isAssetRef(region.boundary) || !isAssetRef(region.footprints) || !isAssetRef(region.terrain)
      || !isText(region.featureIdField) || !isText(region.verticalDatum)
      || !Array.isArray(region.objects) || region.objects.some(row => !isText(row?.objectId)
        || !Array.isArray(row.featureIds) || row.featureIds.some(id => !isText(id)))
      || region.depth && (!isAssetRef(region.depth.asset) || !Number.isFinite(Date.parse(region.depth.sampledAt))))))
    throw new ProjectSetupFieldError('spatialRegions')
  if (!setup || ![1, 2].includes(setup.schemaVersion) || !setup.profile || !Array.isArray(setup.profile.modelLayers)
    || !Array.isArray(setup.profile.colorRules) || !setup.profile.registration || !setup.profile.homePreview
    || !validRegistration(setup.profile.registration)
    || setup.profile.homePreview.timeSeriesAsset !== undefined && !isAssetRef(setup.profile.homePreview.timeSeriesAsset)
    || setup.geography !== undefined && !validGeography(setup.geography)
    || !validObjectDatasets(setup.objectDatasets)
    || setup.registry && (setup.registry.templateId !== undefined && !isText(setup.registry.templateId)
      || setup.registry.importSample !== undefined && !isAssetRef(setup.registry.importSample))
    || !['cesium-flood-gate', 'composite-model-studio', 'cesium-layer-studio'].includes(setup.profile.studioMode)
    || site !== undefined && !validSurveyedFacility(site)
    || !Array.isArray(setup.runs) || setup.runs.some(run => !run?.body?.runId || !run.event?.eventId || !run.result)
    || setup.profile.studioMode === 'cesium-flood-gate' && !setup.flood
    || setup.flood && (!setup.flood.scene?.model || !setup.flood.terrain?.assetId
      || !setup.flood.resultId || !setup.flood.pointId || !setup.flood.scene.objectId
      || setup.flood.sourceFrames && (!Array.isArray(setup.flood.sourceFrames) || setup.flood.sourceFrames.length !== setup.flood.times?.length
        || setup.flood.sourceFrames.some(ref => !ref?.version || !ref.assetId))
      || !Array.isArray(setup.flood.times) || !setup.flood.times.length
      || !setup.flood.times.every((time,i,all) => Number.isFinite(Date.parse(time)) && (i === 0 || Date.parse(time) > Date.parse(all[i-1]))))
    || setup.flood && !validReplay(setup.flood, setup.schemaVersion)
    || setup.iot && (!setup.iot.points || !Array.isArray(setup.iot.rules) || !setup.iot.modelAsset?.assetId
      || setup.iot.productReferences && !Array.isArray(setup.iot.productReferences)
      || setup.iot.trial && (!setup.iot.trial.template || !Array.isArray(setup.iot.trial.messages) || !Array.isArray(setup.iot.trial.bindings)))) {
    throw new Error('项目配置格式无效')
  }
  return setup
}

function isText(value: unknown): value is string {
  return typeof value === 'string' && !!value.trim()
}

function isAssetRef(value: AssetRef | undefined): boolean {
  return isText(value?.assetId) && isText(value?.version)
}

function validObjectDatasets(value: ObjectDataset[] | undefined): boolean {
  return value === undefined || Array.isArray(value) && value.every((dataset, index) =>
    !!dataset && [dataset.id, dataset.labelZh, dataset.labelEn, dataset.objectField].every(isText)
    && value.findIndex(other => other?.id === dataset.id) === index
    && isAssetRef(dataset.asset) && (dataset.rowsField === undefined || isText(dataset.rowsField))
    && Array.isArray(dataset.columns) && dataset.columns.length > 0 && dataset.columns.every((column, columnIndex) =>
      !!column && [column.field, column.labelZh, column.labelEn].every(isText)
      && dataset.columns.findIndex(other => other?.field === column.field) === columnIndex
      && (column.unit === undefined || isText(column.unit))
      && (column.decimals === undefined || Number.isInteger(column.decimals) && column.decimals >= 0 && column.decimals <= 12)))
}

function validSurveyedFacility(site: NonNullable<SceneProfile['surveyedFacility']>) {
  const bindings = site.replayBindings
  return [site.id, site.buttonZh, site.buttonEn, site.nameZh, site.nameEn, site.sourceZh, site.sourceEn].every(isText)
    && isAssetRef(site.model) && (site.replay === undefined || isAssetRef(site.replay))
    && (bindings === undefined || (Array.isArray(bindings) && bindings.length <= 64
      && (!bindings.length || isAssetRef(site.replay))
      && bindings.every(item => !!item && [item.zoneId, item.pointId, item.deviceId, item.channelCode].every(isText))
      && new Set(bindings.map(item => item.zoneId)).size === bindings.length
      && new Set(bindings.map(item => item.pointId)).size === bindings.length))
}

function validFacilityAnchor(anchor: NonNullable<SceneProfile['surveyedFacility']>['anchor'] | undefined) {
  return !!anchor && Number.isFinite(anchor.longitude) && Math.abs(anchor.longitude) <= 180
    && Number.isFinite(anchor.latitude) && Math.abs(anchor.latitude) <= 90
    && Number.isFinite(anchor.heightM) && isText(anchor.verticalDatum)
}

export function validGeographicBounds(bounds: unknown): bounds is GeographicBounds {
  if (!Array.isArray(bounds) || bounds.length !== 4 || !bounds.every(Number.isFinite)) return false
  const [west, south, east, north] = bounds
  return west >= -180 && east <= 180 && south >= -90 && north <= 90 && west < east && south < north
}

function validSpatialExtent(extent: ProjectSpatialExtent | undefined): boolean {
  if (!extent || !validGeographicBounds(extent.bounds)) return false
  if (extent.mode !== undefined && !['radius', 'bounds'].includes(extent.mode)) return false
  if (extent.centerLon !== undefined && (!Number.isFinite(extent.centerLon) || Math.abs(extent.centerLon) > 180)) return false
  if (extent.centerLat !== undefined && (!Number.isFinite(extent.centerLat) || Math.abs(extent.centerLat) > 90)) return false
  if (extent.radiusM !== undefined && (!Number.isFinite(extent.radiusM) || extent.radiusM < 50 || extent.radiusM > 500000)) return false
  if (extent.verticalDatum !== undefined && !isText(extent.verticalDatum)) return false
  if (extent.elevationStatus !== undefined && !['verified', 'pending'].includes(extent.elevationStatus)) return false
  if (extent.geoidOffsetM !== undefined && extent.geoidOffsetM !== null && !Number.isFinite(extent.geoidOffsetM)) return false
  return true
}

function validGeography(value: ProjectGeography) {
  if (!value) return false
  const hasExtent = value.extent !== undefined
  const hasRegion = value.region !== undefined
  if (hasExtent && !validSpatialExtent(value.extent)) return false
  if ((!hasExtent && !hasRegion || value.scene !== undefined) && !isAssetRef(value.scene)) return false
  if ((!hasExtent && !hasRegion || value.image !== undefined) && !isAssetRef(value.image)) return false
  if (value.globe !== undefined && !isAssetRef(value.globe)
    || value.sources !== undefined && (!Array.isArray(value.sources) || !value.sources.every(isAssetRef))) return false
  if (value.attribution !== undefined) {
    const credit = value.attribution
    if (!credit || !isText(credit.labelZh) || !isText(credit.labelEn)) return false
    if (credit.url !== undefined) {
      try {
        const url = new URL(credit.url)
        if (url.protocol !== 'https:' || !url.hostname || url.username || url.password) return false
      } catch { return false }
    }
  }
  const region = value.region
  if (region === undefined) return true
  if (!region || !Array.isArray(region.imagery) || !region.imagery.every(layer => !!layer
    && isAssetRef(layer.asset) && validGeographicBounds(layer.bounds) && isText(layer.credit)
    && Number.isInteger(layer.minimumLevel) && layer.minimumLevel >= 0 && layer.minimumLevel <= 24)) return false
  const terrain = region.terrain
  return terrain === undefined ? region.imagery.length > 0
    : !!terrain && isAssetRef(terrain.asset) && isText(terrain.verticalDatum) && isText(terrain.credit)
}

function validRegistration(spec: SceneProfile['registration']) {
  if (spec.primaryVersion !== undefined && (typeof spec.primaryVersion !== 'string' || !spec.primaryVersion.trim()
    || typeof spec.primaryAssetId !== 'string' || !spec.primaryAssetId.trim())) return false
  if (spec.checkPoints === undefined) return true
  const ids = new Set<string>()
  return Array.isArray(spec.checkPoints) && spec.checkPoints.every(point => {
    if (typeof point?.id !== 'string' || !point.id.trim() || ids.has(point.id.trim())) return false
    ids.add(point.id.trim())
    return [point.target, point.before, point.after].every(coordinates =>
      Array.isArray(coordinates) && coordinates.length === 3 && coordinates.every(Number.isFinite))
      && Number.isFinite(point.toleranceM) && point.toleranceM > 0
  })
}

function validReplay(flood: ProjectFloodSetup, version: number): boolean {
  const policy = flood.replay
  if (!policy) return version === 1
  if (!Number.isFinite(policy.thresholdM) || policy.thresholdM < 0 || !Number.isInteger(policy.initialIndex)
    || policy.initialIndex < 0 || policy.initialIndex >= flood.times.length || !Array.isArray(policy.leadMinutes)
    || policy.leadMinutes.some((v,i,a) => !Number.isFinite(v) || v <= (i ? a[i-1] : 0))
    || policy.leadMinutes.length && flood.times.length < 2 || !policy.timeZone) return false
  try { new Intl.DateTimeFormat('en', { timeZone: policy.timeZone }); return true } catch { return false }
}

export function effectiveSetup(doc: ProjectSetup): ProjectSetup {
  const flags = doc.capabilities
  if (!flags) return doc
  const view = { ...doc }
  if (flags.analysis === false) view.spatialRegions = undefined
  if (view.workflows) view.workflows = {
    ...view.workflows, duty: flags.duty === false ? undefined : view.workflows.duty, offline: flags.offline === false ? undefined : view.workflows.offline,
    blueprint: flags.blueprint === false ? undefined : view.workflows.blueprint,
  }
  if (flags.iot === false) view.iot = undefined
  if (flags.twin === false) view.twin = undefined
  if (flags.comparison === false) view.comparison = undefined
  if (flags.analysis === false) { view.runs = []; view.services = [] }
  if (flags.scene === false || flags.flood === false) {
    view.flood = undefined
    const nextStudioMode = view.profile.studioMode === 'cesium-layer-studio' && flags.scene !== false
      ? 'cesium-layer-studio'
      : 'composite-model-studio'
    view.profile = { ...view.profile, studioMode: nextStudioMode, surveyedFacility: undefined,
      homePreview: { ...view.profile.homePreview, mode:'gis-metrics' } }
  }
  if (flags.scene === false) {
    view.geography = undefined
    view.profile = { ...view.profile, modelLayers: [], resultBindings: [], resultBinding: undefined, colorRules: [],
      registration: { ...view.profile.registration, primaryAssetId:'', primaryVersion:undefined,
        checkPoints:undefined, supportsBuiltinJob:false } }
  }
  return view
}
