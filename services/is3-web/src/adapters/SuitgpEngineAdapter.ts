import type {
  FrameRequest, IotMarker, OpenSceneOptions, PickedTwinElement, SceneCameraView,
  SceneEngineAdapter, SceneFrame, SceneFrameSource,
} from './SceneEngineAdapter'

// Implemented by the licensed SDK integration supplied with the authorized SUITGP project.
// This boundary keeps SDK-specific coordinates and Viewer/Project instances outside the platform UI.
export interface SuitgpProjectSession {
  paintOverlay(frame: SceneFrame, request: FrameRequest): Promise<void>
  putSensorLabel(marker: IotMarker): Promise<void>
  listenForPick(handler: (element: PickedTwinElement) => void): () => void
  currentView(): Promise<SceneCameraView>
  setView(view: SceneCameraView): Promise<void>
  close(): Promise<void>
}

export type SuitgpConnection = (input: {
  container: HTMLElement
  projectId: string
  shortLivedToken: string
  allowedObjectIds?: readonly string[]
}) => Promise<SuitgpProjectSession>

export class SuitgpEngineAdapter implements SceneEngineAdapter {
  readonly mode = 'suitgp' as const
  private session?: SuitgpProjectSession
  private frameRequest?: AbortController
  private unsubscribe?: () => void
  private picked?: (element: PickedTwinElement) => void
  private scope?: Set<string>
  private revision = 0

  constructor(private readonly connect: SuitgpConnection | undefined,
              private readonly loadFrame: SceneFrameSource) {}

  async openScene(options: OpenSceneOptions): Promise<void> {
    await this.dispose()
    if (!this.connect || !options.suitgpProjectId || !options.shortLivedToken) {
      throw new Error('SUITGP_REQUIRES_AUTHORIZED_PROJECT')
    }
    const revision = this.revision
    this.scope = options.allowedObjectIds ? new Set(options.allowedObjectIds.map(String)) : undefined
    const session = await this.connect({
      container: options.container, projectId: options.suitgpProjectId, shortLivedToken: options.shortLivedToken,
      allowedObjectIds: options.allowedObjectIds,
    })
    if (revision !== this.revision) {
      await session.close()
      return
    }
    this.session = session
    this.unsubscribe = session.listenForPick(raw => {
      const objectId = String(raw.objectId)
      if (this.permitted(objectId)) this.picked?.({ ...raw, objectId, bimElementId: String(raw.bimElementId) })
    })
  }

  async setResultFrame(request: FrameRequest): Promise<void> {
    const session = this.requireProject()
    this.frameRequest?.abort()
    const controller = new AbortController()
    this.frameRequest = controller
    let frame: SceneFrame
    try {
      frame = await this.loadFrame(request, controller.signal)
    } catch (error) {
      if (controller.signal.aborted) return
      throw error
    }
    if (controller.signal.aborted || this.session !== session) return
    if (frame.kind !== 'raster') frame = { ...frame, points: frame.points.filter(point => this.permitted(String(point.objectId))) }
    await session.paintOverlay(frame, request)
  }

  async upsertIotMarker(marker: IotMarker): Promise<void> {
    const pointId = String(marker.pointId)
    if (this.permitted(pointId)) await this.requireProject().putSensorLabel({
      ...marker, markerId: String(marker.markerId), pointId, bimElementId: String(marker.bimElementId),
    })
  }

  onPickElement(handler: (picked: PickedTwinElement) => void) { this.picked = handler }
  getView(): Promise<SceneCameraView> { return this.requireProject().currentView() }
  restoreView(view: SceneCameraView): Promise<void> { return this.requireProject().setView(view) }

  async dispose(): Promise<void> {
    this.revision++
    this.frameRequest?.abort()
    this.frameRequest = undefined
    this.unsubscribe?.()
    this.unsubscribe = undefined
    const session = this.session
    this.session = undefined
    await session?.close()
  }

  private permitted(id: string) { return !this.scope || this.scope.has(id) }

  private requireProject() {
    if (!this.session) throw new Error('SUITGP_REQUIRES_AUTHORIZED_PROJECT')
    return this.session
  }
}
