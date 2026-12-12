import {
  Axis, BoundingSphere, CameraEventType, Cartesian2, Cartesian3, CesiumWidget, Color, ColorGeometryInstanceAttribute, ComponentDatatype,
  DistanceDisplayCondition, EasingFunction, Ellipsoid, Geometry,
  GeometryAttribute, GeometryAttributes, GeometryInstance, Globe, Label, LabelCollection, Material, MaterialAppearance, Matrix4,
  Math as CesiumMath, Model, PerspectiveFrustum, PerInstanceColorAppearance, PointPrimitiveCollection, PolygonGeometry, PolygonHierarchy, PolylineCollection, Primitive, PrimitiveType,
  Rectangle, ScreenSpaceEventHandler, ScreenSpaceEventType, SkyAtmosphere, Transforms, VerticalOrigin,
} from 'cesium'
import 'cesium/Build/Cesium/Widgets/widgets.css'
import type {
  Enu, FrameRequest, IotMarker, OpenSceneOptions, PickedTwinElement, RasterFrame,
  SceneCameraView, SceneEngineAdapter, SceneFrame, SceneFrameSource,
} from './SceneEngineAdapter'
import { FacilityDatumMismatch } from './SceneEngineAdapter'
import { rasterTexture, ruleColor, sampleRaster } from './rasterGrid'
import { CesiumGeography, type GeographyOptions, type GeographyLayer } from './CesiumGeography'
import type { PlatformClient } from '../api/platformClient'
import type { FacilityFrame, FacilityMarker } from '../views/scenes/useFacilityReplay'
import type { SurveyedFacility } from '../views/scenes/sceneProfiles'
import type { SpatialTarget } from '../views/scenes/spatialResultGeometry'
import { SpatialSceneOverlay } from './SpatialSceneOverlay'

interface GeographicOrigin { longitude: number; latitude: number; height: number; crs: string }
interface ModelNode { name?: string; extras?: { objectId?: string | number } }
interface ModelDocument { nodes?: ModelNode[]; buffers?: { uri?: string }[]; images?: { uri?: string }[] }
interface PickResult {
  id?: PickedTwinElement | { spatialKey: string }
  detail?: { node?: { name?: string; node?: { name?: string } } }
}

const toCartesian = (p: Enu) => new Cartesian3(p.e, p.n, p.u)
const toEnu = ({ x, y, z }: Cartesian3): Enu => ({ e: x, n: y, u: z })
const tuple = ({ x, y, z }: Cartesian3): SceneCameraView['eye'] => [x, y, z]

export class BuiltinCesiumAdapter implements SceneEngineAdapter {
  readonly mode = 'builtin' as const
  private readonly toWorld: Matrix4
  private readonly toLocal: Matrix4
  private widget?: CesiumWidget
  private creditContainer?: HTMLDivElement
  private geography?: CesiumGeography
  private sceneRequest?: AbortController
  private appearance?: MutationObserver
  private markerBackground = Color.fromCssColorString('#152535')
  private input?: ScreenSpaceEventHandler
  private labels?: LabelCollection
  private model?: Model
  private surveyedModel?: Model
  private surveyedAsset?: SurveyedFacility['model']
  private facilityWater?: Primitive
  private facilityLabels?: LabelCollection
  private cutawayNode?: ReturnType<Model['getNode']>
  private buildingOutlines?: PolylineCollection
  private frameLayer?: Primitive | PointPrimitiveCollection
  private frame?: SceneFrame
  private frameRequest?: AbortController
  private rasterVisible = true
  private buildingOutlinesVisible = true
  private modelVisible = true
  private gaugeVisible = true
  private objects?: Set<string>
  private readonly nodeObjects = new Map<string, string>()
  private readonly markers = new Map<string, Label>()
  private onPick?: (picked: PickedTwinElement) => void
  private spatialOverlay?: SpatialSceneOverlay
  private onSpatialPick?: (key: string) => void
  private onFacilityZonePick?: (zoneId: string) => void
  private focusDistance = 100

  constructor(private readonly origin: GeographicOrigin, private readonly loadFrame: SceneFrameSource) {
    this.toWorld = Transforms.eastNorthUpToFixedFrame(
      Cartesian3.fromDegrees(origin.longitude, origin.latitude, origin.height),
    )
    this.toLocal = Matrix4.inverseTransformation(this.toWorld, new Matrix4())
  }

  async openScene(options: OpenSceneOptions & { geography?: GeographyOptions }): Promise<void> {
    this.releaseScene()
    this.objects = options.allowedObjectIds ? new Set(options.allowedObjectIds.map(String)) : undefined
    const creditContainer = document.createElement('div')
    creditContainer.style.display = 'none'
    creditContainer.setAttribute('aria-hidden', 'true')
    this.creditContainer = creditContainer
    const widget = new CesiumWidget(options.container, {
      baseLayer: false, globe: options.geography ? new Globe() : false,
      skyBox: false, skyAtmosphere: options.geography ? new SkyAtmosphere() : false,
      // 驾驶舱的测区和视角已确定，避免先绘制一遍默认地球。
      useDefaultRenderLoop: !options.geography?.surveyFile,
      requestRenderMode: true, showRenderLoopErrors: false,
      creditContainer,
    })
    this.widget = widget
    const request = new AbortController()
    this.sceneRequest = request
    const applyAppearance = () => {
      const colors = getComputedStyle(options.container)
      const sceneColor = colors.getPropertyValue('--scene-bg').trim()
      const markerColor = colors.getPropertyValue('--scene-label').trim()
      widget.scene.backgroundColor = Color.fromCssColorString(sceneColor || '#10202d')
      this.markerBackground = Color.fromCssColorString(markerColor || '#152535')
      for (const marker of this.markers.values()) marker.backgroundColor = this.markerBackground
      const facilityLabels = this.facilityLabels
      if (facilityLabels) {
        for (let i = 0; i < facilityLabels.length; i++) facilityLabels.get(i).backgroundColor = this.markerBackground
      }
      widget.scene.requestRender()
    }
    applyAppearance()
    this.appearance = new MutationObserver(applyAppearance)
    this.appearance.observe(document.documentElement, { attributes: true, attributeFilter: ['data-theme'] })
    this.bindSceneInput(widget, request.signal)
    this.labels = widget.scene.primitives.add(new LabelCollection({ show: this.gaugeVisible }))

    try {
      // 文件下载不依赖高程。挂载模型前仍须等待地形基准和显示偏移就绪。
      if (options.geography) this.geography = new CesiumGeography(widget, this.toWorld, this.toLocal, this.origin.height)
      const [bytes] = await Promise.all([
        options.modelAssetUrl ? this.readModel(options, request.signal) : undefined,
        options.geography && this.geography?.open(options.geography, request.signal),
      ])
      if (request.signal.aborted) return
      if (bytes) await this.loadModel(bytes, widget)
      if (this.widget === widget) {
        if (options.geography?.surveyFile) widget.useDefaultRenderLoop = true
        widget.scene.requestRender()
      }
    } catch (error) {
      if (this.widget === widget) await this.dispose()
      throw error
    }
  }

  private setOrbit(widget: CesiumWidget, earth: boolean) {
    const controls = widget.scene.screenSpaceCameraController
    controls.rotateEventTypes = earth ? CameraEventType.LEFT_DRAG : []
    controls.tiltEventTypes = earth ? CameraEventType.PINCH : [CameraEventType.LEFT_DRAG, CameraEventType.PINCH]
  }

  private bindSceneInput(widget: CesiumWidget, signal: AbortSignal) {
    const { canvas, camera, scene } = widget
    const controls = scene.screenSpaceCameraController
    controls.enableCollisionDetection = false
    controls.zoomEventTypes = [CameraEventType.WHEEL, CameraEventType.PINCH]
    controls.inertiaSpin = 0
    controls.inertiaZoom = 0
    this.setOrbit(widget, false)

    // Cesium 的三维模式不处理 translateEventTypes，右键按视平面的像素比例平移。
    let pan: { position: Cartesian2; pixelSize: Cartesian2 } | undefined
    const stopPan = () => { pan = undefined }
    const input = widget.screenSpaceEventHandler
    this.input = input
    input.setInputAction(({ position }: { position: Cartesian2 }) => {
      const width = canvas.clientWidth
      const height = canvas.clientHeight
      if (!width || !height) return
      const center = new Cartesian2(width / 2, height / 2)
      const ray = camera.getPickRay(center)
      const surface = (ray && scene.globe?.pick(ray, scene)) ?? camera.pickEllipsoid(center, scene.ellipsoid)
      const distance = surface ? Cartesian3.distance(camera.positionWC, surface) : this.focusDistance
      pan = {
        position: Cartesian2.clone(position),
        pixelSize: camera.frustum.getPixelDimensions(width, height, distance, 1, new Cartesian2()),
      }
    }, ScreenSpaceEventType.RIGHT_DOWN)
    input.setInputAction(({ endPosition }: { endPosition: Cartesian2 }) => {
      if (!pan) return
      camera.moveRight((pan.position.x - endPosition.x) * pan.pixelSize.x)
      camera.moveUp((endPosition.y - pan.position.y) * pan.pixelSize.y)
      Cartesian2.clone(endPosition, pan.position)
      scene.requestRender()
    }, ScreenSpaceEventType.MOUSE_MOVE)
    input.setInputAction(stopPan, ScreenSpaceEventType.RIGHT_UP)
    canvas.addEventListener('lostpointercapture', stopPan, { signal })
    input.setInputAction(({ position }: { position: Cartesian2 }) => this.pick(position), ScreenSpaceEventType.LEFT_CLICK)

    const stopTracking = scene.postRender.addEventListener(() => {
      const { positionWC: eye, directionWC: direction } = camera
      const view = [...tuple(eye), ...tuple(direction)].map((value, index) => value.toFixed(index < 3 ? 6 : 9)).join(',')
      if (canvas.dataset.camera !== view) canvas.dataset.camera = view
    })
    signal.addEventListener('abort', stopTracking, { once: true })
  }

  private async readModel(options: OpenSceneOptions, signal: AbortSignal) {
    const url = new URL(options.modelAssetUrl!, window.location.origin)
    if (url.origin !== window.location.origin || !/^\/(api|poc)\/v1\/assets\//.test(url.pathname)) {
      throw new Error('The model must be loaded through the authorized asset route')
    }
    const headers = new Headers()
    if (options.modelAuthorization) headers.set('Authorization', options.modelAuthorization)
    if (options.modelSessionContext) headers.set('X-IS3-Session-Context', options.modelSessionContext)
    const response = await fetch(url, { headers, redirect: 'error', credentials: 'same-origin', signal })
    if (!response.ok) throw new Error(`Cannot read scene asset (${response.status})`)
    return response.arrayBuffer()
  }

  private async loadModel(bytes: ArrayBuffer, widget: CesiumWidget) {
    const { document, binary } = inspectModel(bytes)
    const nodes = new Map<string, string>()
    for (const node of document.nodes ?? []) {
      if (node.name && node.extras?.objectId !== undefined) nodes.set(node.name, String(node.extras.objectId))
    }
    if (this.widget !== widget) return
    const localAsset = URL.createObjectURL(new Blob([bytes], { type: binary ? 'model/gltf-binary' : 'model/gltf+json' }))
    const model = await Model.fromGltfAsync({
      // The controlled model uses E/U/-N in its glTF node translations. Apply only the Y-up correction.
      url: localAsset, modelMatrix: this.presentationMatrix(), forwardAxis: Axis.X, scene: widget.scene, allowPicking: true,
    }).finally(() => URL.revokeObjectURL(localAsset))
    if (this.widget !== widget) {
      model.destroy()
      return
    }
    this.nodeObjects.clear()
    nodes.forEach((object, node) => this.nodeObjects.set(node, object))
    if (this.objects) {
      model.readyEvent.addEventListener(() => {
        for (const [name, object] of nodes) {
          const node = model.getNode(name)
          if (node && !this.permitted(object)) node.show = false
        }
      })
    }
    model.show = this.modelVisible
    this.model = widget.scene.primitives.add(model)
  }

  setBuildingOutlines(rings: readonly (readonly (readonly number[])[])[], referenceHeightM: number): void {
    const { scene } = this.requireScene()
    if (!Number.isFinite(referenceHeightM)) throw new RangeError('The building outline plane needs a finite local height')

    let next: PolylineCollection | undefined
    for (const ring of rings) {
      const corners = ring.map(([longitude, latitude]) => [longitude, latitude])
      const first = corners[0]
      const last = corners[corners.length - 1]
      if (first && last && first[0] === last[0] && first[1] === last[1]) corners.pop()
      if (corners.length < 3 ||
        corners.some(([longitude, latitude]) => !Number.isFinite(longitude) || Math.abs(longitude) > 180 ||
          !Number.isFinite(latitude) || Math.abs(latitude) > 90) ||
        new Set(corners.map(corner => corner.join(','))).size < 3) continue

      const positions = corners.map(([longitude, latitude]) => {
        const world = Cartesian3.fromDegrees(longitude, latitude, this.origin.height)
        const local = Matrix4.multiplyByPoint(this.toLocal, world, new Cartesian3())
        local.z = referenceHeightM
        return local
      })
      next ??= new PolylineCollection({ modelMatrix: this.presentationMatrix(), show: this.buildingOutlinesVisible })
      next.add({
        positions, loop: true, width: 1.6,
        material: Material.fromType('Color', { color: Color.fromCssColorString('#9abdb0').withAlpha(0.9) }),
      })
    }

    if (this.buildingOutlines) scene.primitives.remove(this.buildingOutlines)
    this.buildingOutlines = next ? scene.primitives.add(next) : undefined
    scene.requestRender()
  }

  setBuildingOutlinesVisible(visible: boolean): void {
    this.buildingOutlinesVisible = visible
    if (this.buildingOutlines) this.buildingOutlines.show = visible
    this.widget?.scene.requestRender()
  }

  setModelVisible(visible: boolean): void {
    this.modelVisible = visible
    if (this.model) this.model.show = visible
    this.widget?.scene.requestRender()
  }

  setGaugeVisible(visible: boolean): void {
    this.gaugeVisible = visible
    if (this.labels) this.labels.show = visible
    this.widget?.scene.requestRender()
  }

  async setResultFrame(request: FrameRequest): Promise<void> {
    const widget = this.requireScene()
    this.frameRequest?.abort()
    const pending = new AbortController()
    this.frameRequest = pending
    let frame: SceneFrame
    try {
      frame = await this.loadFrame(request, pending.signal)
    } catch (error) {
      if (pending.signal.aborted) return
      throw error
    }
    if (pending.signal.aborted || widget !== this.widget) return
    if (frame.kind === 'raster' && this.geography) {
      this.geography.setRaster(frame, this.rasterVisible)
      this.frame = frame
      return
    }
    const next = frame.kind === 'raster' ? this.drawRaster(frame) : this.drawPoints(frame, request)
    if (frame.kind === 'raster') next.show = this.rasterVisible
    if (this.frameLayer) widget.scene.primitives.remove(this.frameLayer)
    this.frameLayer = widget.scene.primitives.add(next)
    this.frame = frame
    widget.scene.requestRender()
  }

  setRasterVisible(visible: boolean) {
    this.rasterVisible = visible
    this.geography?.setRasterVisible(visible)
    if (this.frame?.kind === 'raster' && this.frameLayer && this.widget) {
      this.frameLayer.show = visible
      this.widget.scene.requestRender()
    }
  }

  setGeographicLayer(name: GeographyLayer, visible: boolean) {
    this.geography?.setLayer(name, visible)
  }

  setDepthHighlightVisible(visible: boolean) {
    this.geography?.setDepthHighlightVisible(visible)
  }

  async locateFacility(site: SurveyedFacility, api: PlatformClient, signal: AbortSignal, duration: number) {
    const widget = this.requireScene()
    const scene = widget.scene
    const { longitude, latitude, heightM, verticalDatum } = site.anchor
    if (this.geography?.terrainDatum !== verticalDatum) throw new FacilityDatumMismatch()
    const anchor = Transforms.eastNorthUpToFixedFrame(Cartesian3.fromDegrees(longitude, latitude, heightM))
    if (this.surveyedModel && (this.surveyedAsset?.assetId !== site.model.assetId || this.surveyedAsset.version !== site.model.version)) {
      this.leaveFacility(true)
    }
    if (!this.surveyedModel) {
      const file = await api.readFile(site.model, signal, undefined, 'scene-model')
      const blob = await file.blob()
      if (signal.aborted) return
      const url = URL.createObjectURL(blob)
      try {
        const model = await Model.fromGltfAsync({ url, scene, modelMatrix: anchor, forwardAxis: Axis.X, allowPicking: false })
        if (signal.aborted || widget !== this.widget) { model.destroy(); return }
        this.surveyedModel = scene.primitives.add(model)
        this.surveyedAsset = site.model
      } finally { URL.revokeObjectURL(url) }
    }
    const model = this.surveyedModel!
    model.modelMatrix = anchor
    const surface = scene.globe.translucency
    surface.rectangle = Rectangle.fromDegrees(longitude - .00017, latitude - .00015,
      longitude + .00017, latitude + .00015)
    surface.frontFaceAlpha = 0.18
    surface.backFaceAlpha = 0.18
    surface.enabled = true
    scene.globe.depthTestAgainstTerrain = false
    scene.requestRender()
    const localPoint = (e: number, n: number, u: number) => tuple(Matrix4.multiplyByPoint(this.toLocal,
      Matrix4.multiplyByPoint(anchor, new Cartesian3(e, n, u), new Cartesian3()), new Cartesian3()))
    await this.restoreView({ crs: this.origin.crs, target: localPoint(0, 0, 1.25),
      eye: localPoint(36, 43, 35), fovDeg: 52 }, duration)
    if (signal.aborted || model.ready) return
    await new Promise<void>((resolve, reject) => {
      const finish = (error?: unknown) => {
        removeReady(); removeError(); signal.removeEventListener('abort', abort); window.clearTimeout(timer)
        if (error) reject(error)
        else resolve()
      }
      const abort = () => finish()
      const removeReady = model.readyEvent.addEventListener(() => finish())
      const removeError = model.errorEvent.addEventListener(error => finish(error))
      const timer = window.setTimeout(() => finish(new Error('设施模型未能完成绘制')), 20000)
      signal.addEventListener('abort', abort, { once: true })
      scene.requestRender()
    })
  }

  setFacilityWater(site?: SurveyedFacility, frame?: FacilityFrame, markers: FacilityMarker[] = [],
                   selectedZoneId?: string, onSelectZone?: (zoneId: string) => void): number {
    const scene = this.widget?.scene
    if (!scene) return 0
    this.onFacilityZonePick = onSelectZone
    if (this.facilityWater) scene.primitives.remove(this.facilityWater)
    if (this.facilityLabels) scene.primitives.remove(this.facilityLabels)
    this.facilityWater = undefined
    this.facilityLabels = undefined
    delete scene.canvas.dataset.facilityPointIds
    delete scene.canvas.dataset.facilityZoneIds
    delete scene.canvas.dataset.selectedFacilityZone
    if (this.cutawayNode) this.cutawayNode.show = true
    this.cutawayNode = undefined
    scene.requestRender()
    if (!site || !frame || !this.surveyedModel?.ready) return 0
    this.cutawayNode = this.surveyedModel.getNode(site.id + '-upper')
    if (this.cutawayNode) this.cutawayNode.show = false
    const anchor = this.surveyedModel.modelMatrix
    if (markers.length) {
      const labels = new LabelCollection()
      this.facilityLabels = scene.primitives.add(labels)
      for (const point of markers) {
        const active = !!selectedZoneId && (point.zoneId === selectedZoneId || point.zoneObjectId === selectedZoneId)
        labels.add({
          id: point.zoneId ? { facilityZoneId: point.zoneId } : undefined,
          text: point.label,
          position: Matrix4.multiplyByPoint(anchor, new Cartesian3(...point.position), new Cartesian3()),
          font: active ? 'bold 13px sans-serif' : '13px sans-serif',
          showBackground: true,
          backgroundColor: active ? Color.fromCssColorString('#0d5c75').withAlpha(0.95) : this.markerBackground,
          pixelOffset: new Cartesian2(0, -24),
          verticalOrigin: VerticalOrigin.BOTTOM, disableDepthTestDistance: Number.POSITIVE_INFINITY,
        })
      }
      scene.canvas.dataset.facilityPointIds = markers.map(point => point.pointId).join(',')
      scene.canvas.dataset.facilityZoneIds = markers.map(point => point.zoneObjectId || point.zoneId || point.pointId).join(',')
    }
    if (selectedZoneId) scene.canvas.dataset.selectedFacilityZone = selectedZoneId
    const instances = frame.zones.filter(z => z.wetRing.length >= 3).map(z => {
      const positions = z.wetRing.map(([e, n]) => Matrix4.multiplyByPoint(anchor,
        new Cartesian3(e, n, z.depthM + .015), new Cartesian3()))
      const active = selectedZoneId === z.zoneId
      const color = active
        ? Color.fromCssColorString('#22d3ee').withAlpha(.95)
        : Color.lerp(Color.fromCssColorString('#69ecf3'), Color.fromCssColorString('#1362d1'),
          Math.min(1, z.depthM / .4), new Color()).withAlpha(.88)
      return new GeometryInstance({
        id: { facilityZoneId: z.zoneId },
        geometry: new PolygonGeometry({ polygonHierarchy: new PolygonHierarchy(positions), perPositionHeight: true,
          vertexFormat: PerInstanceColorAppearance.FLAT_VERTEX_FORMAT }),
        attributes: { color: ColorGeometryInstanceAttribute.fromColor(color) },
      })
    })
    if (instances.length) this.facilityWater = scene.primitives.add(new Primitive({
      geometryInstances: instances, asynchronous: false, allowPicking: true,
      appearance: new PerInstanceColorAppearance({ flat: true, translucent: true,
        renderState: { depthTest: { enabled: false }, depthMask: false } }),
    }))
    return instances.length
  }

  leaveFacility(retry = false) {
    const scene = this.widget?.scene
    if (!scene?.globe) return
    this.setFacilityWater()
    scene.globe.translucency.enabled = false
    scene.globe.depthTestAgainstTerrain = true
    if (retry && this.surveyedModel) {
      scene.primitives.remove(this.surveyedModel)
      this.surveyedModel = undefined
    }
    scene.requestRender()
  }

  viewEarth(duration = 0): Promise<void> {
    const widget = this.requireScene()
    const frustum = widget.camera.frustum
    const fallbackAngle = Math.PI / 4
    const visibleAngle = frustum instanceof PerspectiveFrustum
      ? Math.min(frustum.fov ?? fallbackAngle, frustum.fovy ?? fallbackAngle) : fallbackAngle
    const radius = Ellipsoid.WGS84.maximumRadius
    this.focusDistance = radius / Math.sin(visibleAngle * .4) - radius
    this.setOrbit(widget, true)
    return this.moveCamera(widget, {
      destination: Cartesian3.fromDegrees(this.origin.longitude, this.origin.latitude, this.focusDistance),
      orientation: { heading: 0, pitch: -Math.PI / 2, roll: 0 },
    }, duration)
  }

  private moveCamera(widget: CesiumWidget, target: Pick<Parameters<CesiumWidget['camera']['flyTo']>[0],
    'destination' | 'orientation'>, duration: number): Promise<void> {
    if (duration <= 0) {
      widget.camera.cancelFlight()
      widget.camera.setView(target)
      widget.scene.requestRender()
      return Promise.resolve()
    }
    return new Promise(resolve => {
      widget.camera.flyTo({ ...target, duration, easingFunction: EasingFunction.SINUSOIDAL_IN_OUT,
        complete: resolve, cancel: resolve })
      widget.scene.requestRender()
    })
  }

  private drawRaster(frame: RasterFrame) {
    const { grid, elevation } = frame
    const right = grid.xul + grid.cellSize * grid.columns
    const bottom = grid.yul - grid.cellSize * grid.rows
    const positions = new Float64Array([
      grid.xul, grid.yul, elevation, grid.xul, bottom, elevation,
      right, bottom, elevation, right, grid.yul, elevation,
    ])
    const attributes = new GeometryAttributes()
    attributes.position = new GeometryAttribute({ componentDatatype: ComponentDatatype.DOUBLE, componentsPerAttribute: 3, values: positions })
    attributes.normal = new GeometryAttribute({ componentDatatype: ComponentDatatype.FLOAT, componentsPerAttribute: 3, values: new Float32Array([0, 0, 1, 0, 0, 1, 0, 0, 1, 0, 0, 1]) })
    attributes.st = new GeometryAttribute({ componentDatatype: ComponentDatatype.FLOAT, componentsPerAttribute: 2, values: new Float32Array([0, 1, 0, 0, 1, 0, 1, 1]) })
    return new Primitive({
      geometryInstances: new GeometryInstance({
        geometry: new Geometry({
          attributes,
          indices: new Uint16Array([0, 1, 2, 0, 2, 3]), primitiveType: PrimitiveType.TRIANGLES,
          boundingSphere: BoundingSphere.fromVertices(Array.from(positions)),
        }),
      }),
      modelMatrix: this.toWorld,
      appearance: new MaterialAppearance({
        material: Material.fromType('Image', { image: rasterTexture(frame), color: new Color(1, 1, 1, 0.86) }),
        flat: true, translucent: true,
      }),
      asynchronous: false,
    })
  }

  private drawPoints(frame: Exclude<SceneFrame, RasterFrame>, request: FrameRequest) {
    const points = new PointPrimitiveCollection({ modelMatrix: this.toWorld })
    for (const point of frame.points) {
      const objectId = String(point.objectId)
      if (!this.permitted(objectId)) continue
      points.add({
        id: { objectId, bimElementId: objectId, worldCoord: { ...point.coord, crs: this.origin.crs }, displayedValue: point.value },
        position: toCartesian(point.coord), pixelSize: 12, outlineWidth: 1, outlineColor: Color.WHITE,
        color: Color.fromCssColorString(point.color ?? ruleColor(point.value, request.conditionRules, '#60c6ee')),
      })
    }
    return points
  }

  async upsertIotMarker(marker: IotMarker): Promise<void> {
    const widget = this.requireScene()
    const markerId = String(marker.markerId)
    const objectId = String(marker.pointId)
    if (!this.permitted(objectId) || !this.labels) return
    const style = {
      id: { objectId, bimElementId: String(marker.bimElementId), worldCoord: { ...marker.coord, crs: this.origin.crs } },
      text: marker.label, position: Matrix4.multiplyByPoint(this.presentationMatrix(), toCartesian(marker.coord), new Cartesian3()),
      fillColor: Color.fromCssColorString(marker.color),
    }
    const existing = this.markers.get(markerId)
    if (existing) Object.assign(existing, style)
    else this.markers.set(markerId, this.labels.add({ ...style,
      font: '13px sans-serif', showBackground: true, verticalOrigin: VerticalOrigin.BOTTOM,
      backgroundColor: this.markerBackground,
      disableDepthTestDistance: this.geography ? Number.POSITIVE_INFINITY : undefined,
      distanceDisplayCondition: this.geography ? new DistanceDisplayCondition(0, 5000) : undefined,
    }))
    widget.scene.requestRender()
  }

  async replacePointMarkers(markers: IotMarker[], scopedObjects: string[], selectedPointId?: string): Promise<void> {
    if (!this.labels) return
    this.objects = new Set([...scopedObjects, ...markers.map(item => item.pointId)])
    const byPosition = new Map<string, IotMarker>()
    for (const marker of markers) {
      const { e, n, u } = marker.coord
      const position = JSON.stringify([e, n, u])
      if (!byPosition.has(position) || marker.pointId === selectedPointId) byPosition.set(position, marker)
    }
    const visible = [...byPosition.values()]
    const active = new Set(visible.map(item => item.markerId))
    for (const [id, label] of this.markers) {
      if (!active.has(id)) {
        this.labels.remove(label)
        this.markers.delete(id)
      }
    }
    await Promise.all(visible.map(marker => this.upsertIotMarker(marker)))
    const scene = this.widget?.scene
    if (scene) {
      scene.canvas.dataset.pointMarkerIds = [...this.markers.keys()].join(',')
      scene.requestRender()
    }
  }

  async focusPoint(marker: IotMarker, duration: number): Promise<void> {
    if (!this.permitted(marker.pointId)) return
    const current = await this.getView()
    const z = marker.coord.u + (this.geography?.visualOffset ?? 0)
    const target: SceneCameraView['target'] = [marker.coord.e, marker.coord.n, z]
    const offset = new Cartesian3(...current.eye)
    Cartesian3.subtract(offset, new Cartesian3(...current.target), offset)
    const range = Math.min(120, Math.max(30, Cartesian3.magnitude(offset)))
    Cartesian3.multiplyByScalar(Cartesian3.normalize(offset, offset), range, offset)
    await this.restoreView({ ...current, target, eye: [target[0] + offset.x, target[1] + offset.y, z + offset.z] }, duration)
  }

  onPickElement(handler: (picked: PickedTwinElement) => void): void { this.onPick = handler }

  setSpatialTargets(targets: readonly SpatialTarget[], selection: string | undefined, visible: boolean, onPick: (key: string) => void) {
    if (!this.widget || !this.geography) return
    if (!this.spatialOverlay && targets.length) this.spatialOverlay = new SpatialSceneOverlay(this.widget.scene)
    this.onSpatialPick = onPick
    this.spatialOverlay?.setTargets(targets, selection, visible)
  }

  spatialOverview(view: SceneCameraView, targets: readonly SpatialTarget[]): SceneCameraView {
    const regions = targets.filter(target => target.isRegion)
    const canvas = this.widget?.canvas
    if (!canvas?.clientWidth || !canvas.clientHeight || !regions.length) return view
    const corners = regions.flatMap(({ bounds: [west, south, east, north] }) =>
      Cartesian3.fromDegreesArray([west, south, east, south, east, north, west, north])
        .map(point => Matrix4.multiplyByPoint(this.toLocal, point, new Cartesian3())))
    const sphere = BoundingSphere.fromPoints(corners)
    const target = new Cartesian3(sphere.center.x, sphere.center.y, view.target[2])
    const direction = Cartesian3.subtract(new Cartesian3(...view.eye), new Cartesian3(...view.target), new Cartesian3())
    const aspect = canvas.clientWidth / canvas.clientHeight
    const fov = CesiumMath.toRadians(view.fovDeg ?? 60)
    const halfAngle = Math.atan(Math.tan(fov / 2) * Math.min(aspect, 1 / aspect))
    const distance = Math.max(Cartesian3.magnitude(direction), sphere.radius / Math.sin(halfAngle) * 1.14)
    const offset = Cartesian3.multiplyByScalar(Cartesian3.normalize(direction, direction), distance, direction)
    return { ...view, target: tuple(target), eye: tuple(Cartesian3.add(target, offset, new Cartesian3())) }
  }

  async getView(): Promise<SceneCameraView> {
    const camera = this.requireScene().camera
    const eye = Matrix4.multiplyByPoint(this.toLocal, camera.positionWC, new Cartesian3())
    const worldTarget = Cartesian3.add(camera.positionWC,
      Cartesian3.multiplyByScalar(camera.directionWC, this.focusDistance, new Cartesian3()), new Cartesian3())
    const target = Matrix4.multiplyByPoint(this.toLocal, worldTarget, new Cartesian3())
    const fov = camera.frustum instanceof PerspectiveFrustum ? camera.frustum.fov : undefined
    return {
      eye: tuple(eye), target: tuple(target), crs: this.origin.crs,
      fovDeg: fov === undefined ? undefined : CesiumMath.toDegrees(fov),
    }
  }

  async restoreView(view: SceneCameraView, duration = 0): Promise<void> {
    const widget = this.requireScene()
    if (view.crs !== this.origin.crs) throw new Error('The view coordinate system does not match the scene')
    const eye = Matrix4.multiplyByPoint(this.toWorld, new Cartesian3(...view.eye), new Cartesian3())
    const target = Matrix4.multiplyByPoint(this.toWorld, new Cartesian3(...view.target), new Cartesian3())
    const direction = Cartesian3.subtract(target, eye, new Cartesian3())
    this.focusDistance = Cartesian3.magnitude(direction)
    if (!(this.focusDistance > 0)) throw new Error('The camera target must differ from its position')
    this.setOrbit(widget, this.focusDistance > Ellipsoid.WGS84.maximumRadius)
    Cartesian3.normalize(direction, direction)
    let up = Matrix4.multiplyByPointAsVector(this.toWorld, Cartesian3.UNIT_Z, new Cartesian3())
    if (Math.abs(Cartesian3.dot(direction, up)) > 0.999) {
      up = Matrix4.multiplyByPointAsVector(this.toWorld, Cartesian3.UNIT_Y, new Cartesian3())
    }
    if (view.fovDeg !== undefined && widget.camera.frustum instanceof PerspectiveFrustum) {
      widget.camera.frustum.fov = CesiumMath.toRadians(view.fovDeg)
    }
    await this.moveCamera(widget, { destination: eye, orientation: { direction, up } }, duration)
  }

  async dispose(): Promise<void> { this.releaseScene() }

  private releaseScene() {
    this.onPick = undefined
    this.appearance?.disconnect()
    this.appearance = undefined
    this.frameRequest?.abort()
    this.frameRequest = undefined
    this.sceneRequest?.abort()
    this.sceneRequest = undefined
    this.geography = undefined
    this.spatialOverlay = undefined
    this.onSpatialPick = undefined
    this.onFacilityZonePick = undefined
    this.frame = undefined
    this.frameLayer = undefined
    if (this.input && !this.input.isDestroyed()) this.input.destroy()
    this.input = undefined
    this.labels = undefined
    this.model = undefined
    this.surveyedModel = undefined
    this.surveyedAsset = undefined
    this.facilityWater = undefined
    this.facilityLabels = undefined
    this.cutawayNode = undefined
    this.buildingOutlines = undefined
    this.nodeObjects.clear()
    this.markers.clear()
    this.widget?.camera.cancelFlight()
    this.widget?.destroy()
    this.widget = undefined
    this.creditContainer?.remove()
    this.creditContainer = undefined
  }

  private pick(position: Cartesian2) {
    const { scene } = this.requireScene()
    delete scene.canvas.dataset.spatialPick
    const picked = scene.drillPick(position) as PickResult[]
    let spatialLabel: string | undefined
    for (const item of picked) {
      if (item.id && typeof item.id === 'object' && 'facilityZoneId' in item.id) {
        const zoneId = String((item.id as { facilityZoneId: string }).facilityZoneId)
        scene.canvas.dataset.selectedFacilityZone = zoneId
        this.onFacilityZonePick?.(zoneId)
        return
      }
      if (item.id && typeof item.id === 'object' && 'spatialKey' in item.id) {
        spatialLabel ??= item.id.spatialKey
        continue
      }
      if (item.id?.objectId && this.permitted(item.id.objectId)) {
        this.onPick?.(item.id)
        return
      }
      const name = item.detail?.node?.node?.name ?? item.detail?.node?.name
      const objectId = name ? this.nodeObjects.get(name) : undefined
      if (!objectId || !this.permitted(objectId)) continue
      const world = scene.pickPositionSupported ? scene.pickPosition(position) : undefined
      if (!world) continue
      const coord = toEnu(Matrix4.multiplyByPoint(this.toLocal, world, new Cartesian3()))
      coord.u -= this.geography?.visualOffset ?? 0
      const value = this.frame?.kind === 'raster' ? sampleRaster(this.frame.grid, coord.e, coord.n)?.value : undefined
      this.onPick?.({ objectId, bimElementId: name!, worldCoord: { ...coord, crs: this.origin.crs }, displayedValue: value })
      return
    }
    const key = this.spatialOverlay?.pick(position, spatialLabel, this.geography?.activeSurveyHeight)
    if (key) {
      scene.canvas.dataset.spatialPick = spatialLabel === key ? 'label' : 'surface'
      this.onSpatialPick?.(key)
    }
  }

  private permitted(objectId: string) { return !this.objects || this.objects.has(String(objectId)) }
  private presentationMatrix() {
    return this.geography?.visualOffset
      ? Matrix4.multiplyByTranslation(this.toWorld, new Cartesian3(0, 0, this.geography.visualOffset), new Matrix4())
      : this.toWorld
  }

  private requireScene(): CesiumWidget {
    if (!this.widget) throw new Error('Open a scene before editing its view or layers')
    return this.widget
  }
}

function inspectModel(bytes: ArrayBuffer): { document: ModelDocument; binary: boolean } {
  const header = new DataView(bytes)
  const binary = bytes.byteLength >= 20 && header.getUint32(0, true) === 0x46546c67
  const jsonSize = binary ? header.getUint32(12, true) : bytes.byteLength
  const offset = binary ? 20 : 0
  if (offset + jsonSize > bytes.byteLength || binary && header.getUint32(16, true) !== 0x4e4f534a) {
    throw new Error('Invalid glTF JSON chunk')
  }
  const document: ModelDocument = JSON.parse(new TextDecoder().decode(new Uint8Array(bytes, offset, jsonSize)))
  for (const resource of [...document.buffers ?? [], ...document.images ?? []]) {
    if (resource.uri !== undefined && !resource.uri.startsWith('data:')) {
      throw new Error('Scene resources must be embedded in the authorized glTF asset')
    }
  }
  return { document, binary }
}
