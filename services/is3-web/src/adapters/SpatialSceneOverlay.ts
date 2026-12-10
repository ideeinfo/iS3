import {
  Cartesian2, Cartesian3, Cartographic, ClassificationType, Color, ColorGeometryInstanceAttribute, GeometryInstance,
  GroundPolylineGeometry, GroundPolylinePrimitive, HeightReference, HorizontalOrigin, LabelCollection,
  Math as CesiumMath, PolylineColorAppearance, VerticalOrigin, type Scene,
} from 'cesium'
import { spatialTargetAt, type SpatialTarget } from '../views/scenes/spatialResultGeometry'

const boundaryColor = Color.fromCssColorString('#afe7f8')
const selectedColor = Color.fromCssColorString('#ffe25d')
const labelBackground = Color.fromCssColorString('#142432')

export class SpatialSceneOverlay {
  private targets: readonly SpatialTarget[] = []
  private labels?: LabelCollection
  private outlines?: GroundPolylinePrimitive
  private highlight?: GroundPolylinePrimitive
  private selection?: string
  private visible = false

  constructor(private readonly scene: Scene) {}

  setTargets(targets: readonly SpatialTarget[], selection: string | undefined, visible: boolean) {
    if (this.targets !== targets) {
      this.clear()
      this.targets = targets
      if (targets.length) {
        this.outlines = this.drawOutlines(targets, boundaryColor, 2)
        const labels = this.scene.primitives.add(new LabelCollection({ scene: this.scene }))
        this.labels = labels
        for (const [index, target] of targets.entries()) {
          const below = !target.isRegion && index % 2 === 1
          labels.add({
            id: { spatialKey: target.key }, text: target.id, font: '600 13px sans-serif',
            position: Cartesian3.fromDegrees(...target.anchor), heightReference: HeightReference.CLAMP_TO_GROUND,
            horizontalOrigin: HorizontalOrigin.CENTER, verticalOrigin: below ? VerticalOrigin.TOP : VerticalOrigin.BOTTOM,
            pixelOffset: new Cartesian2(0, below ? 14 : -14),
            showBackground: true, backgroundColor: labelBackground, backgroundPadding: new Cartesian2(6, 4),
            disableDepthTestDistance: Number.POSITIVE_INFINITY,
          })
        }
      }
    }
    if (selection !== this.selection) {
      if (this.highlight) this.scene.primitives.remove(this.highlight)
      const target = this.targets.find(row => row.key === selection)
      this.highlight = target ? this.drawOutlines([target], selectedColor, 3) : undefined
      this.selection = selection
      for (let index = 0; this.labels && index < this.labels.length; index++) {
        const label = this.labels.get(index)
        label.fillColor = this.targets[index].key === selection ? selectedColor : Color.WHITE
      }
    }
    this.visible = visible && targets.length > 0
    if (this.outlines) this.outlines.show = this.visible
    if (this.highlight) this.highlight.show = this.visible
    if (this.labels) this.labels.show = this.visible
    this.scene.requestRender()
  }

  pick(position: Cartesian2, labelKey?: string) {
    if (!this.visible) return
    if (labelKey && this.targets.some(target => target.key === labelKey)) return labelKey
    const { camera, globe } = this.scene
    // Depth gives the position on the visible mesh, including the rooftop.
    // The camera ray supplies the terrain intersection when the depth buffer has no hit.
    const surface = this.scene.pickPositionSupported ? this.scene.pickPosition(position) : undefined
    const ray = surface ? undefined : camera.getPickRay(position)
    const world = surface ?? (ray && globe?.pick(ray, this.scene))
    const coordinate = world && Cartographic.fromCartesian(world)
    return coordinate && spatialTargetAt(this.targets, CesiumMath.toDegrees(coordinate.longitude),
      CesiumMath.toDegrees(coordinate.latitude))?.key
  }

  private drawOutlines(targets: readonly SpatialTarget[], color: Color, width: number): GroundPolylinePrimitive | undefined {
    if (!GroundPolylinePrimitive.isSupported(this.scene)) return
    const geometryInstances = targets.flatMap(target => target.polygons.flatMap(polygon => polygon.map(ring =>
      new GeometryInstance({
        geometry: new GroundPolylineGeometry({ positions: Cartesian3.fromDegreesArray(ring.flat()), width, loop: true }),
        attributes: { color: ColorGeometryInstanceAttribute.fromColor(color) },
      }))))
    return this.scene.primitives.add(new GroundPolylinePrimitive({
      geometryInstances, appearance: new PolylineColorAppearance(), classificationType: ClassificationType.TERRAIN, allowPicking: false,
    }))
  }

  private clear() {
    if (this.labels) this.scene.primitives.remove(this.labels)
    if (this.outlines) this.scene.primitives.remove(this.outlines)
    if (this.highlight) this.scene.primitives.remove(this.highlight)
    this.labels = undefined
    this.outlines = undefined
    this.highlight = undefined
    this.selection = undefined
  }
}
