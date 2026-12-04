export type EngineMode = 'builtin' | 'suitgp'
export type Enu = { e: number; n: number; u: number }

export class FacilityDatumMismatch extends Error {}

export interface SceneCameraView {
  eye: [number, number, number]
  target: [number, number, number]
  fovDeg?: number
  crs: string
}

export interface ConditionColorRule {
  operator: '>=' | '>' | '<=' | '<' | '=='
  threshold: number
  color: string
  alarmLevel: 'Normal' | 'Medium' | 'High'
}

export interface PickedTwinElement {
  objectId: string
  bimElementId: string
  worldCoord: Enu & { crs: string }
  displayedValue?: number | null
}

export interface OpenSceneOptions {
  container: HTMLElement
  sceneId: string
  sceneVersion: string
  suitgpProjectId?: string | null
  shortLivedToken?: string
  modelAssetUrl?: string
  modelAuthorization?: string
  modelSessionContext?: string
  allowedObjectIds?: readonly string[]
}

export interface FrameRequest {
  resultId: string
  gridVersion: string
  simulationTime: string
  conditionRules: ConditionColorRule[]
}

export interface IotMarker {
  markerId: string
  pointId: string
  bimElementId: string
  coord: Enu
  label: string
  color: string
}

export interface FramePoint {
  objectId: string
  coord: Enu
  label: string
  value: number | null
  color?: string
}

export interface RasterFrame {
  kind: 'raster'
  grid: RasterGrid
  elevation: number
  breaks: readonly number[]
  colors: readonly string[]
  depthHighlightM?: number
}

export interface RasterGrid {
  xul: number
  yul: number
  columns: number
  rows: number
  cellSize: number
  noData: number
  values: Float64Array
}

export type SceneFrame = RasterFrame | { kind: 'node' | 'twin_metric' | 'curve'; points: readonly FramePoint[] }
export type SceneFrameSource = (request: FrameRequest, signal: AbortSignal) => Promise<SceneFrame>

export interface SceneEngineAdapter {
  readonly mode: EngineMode
  openScene(options: OpenSceneOptions): Promise<void>
  setResultFrame(options: FrameRequest): Promise<void>
  upsertIotMarker(marker: IotMarker): Promise<void>
  onPickElement(handler: (picked: PickedTwinElement) => void): void
  getView(): Promise<SceneCameraView>
  restoreView(view: SceneCameraView): Promise<void>
  dispose(): Promise<void>
}
