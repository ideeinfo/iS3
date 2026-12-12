import { Cartesian3, Cartographic, Ellipsoid, IntersectionTests, Math as CesiumMath, Ray } from 'cesium'

export type SurveyHeight = (longitude: number, latitude: number) => number | undefined

// 首屏粗瓦片的弦面可能深陷测区地表。沿原射线求测区格网交点，保留更近的屋顶等可见表面。
export function surveyPick(ray: Ray, visible: Cartesian3 | undefined, sample: SurveyHeight) {
  const earth = Ellipsoid.WGS84
  const hit = IntersectionTests.rayEllipsoid(ray, earth)
  if (!hit || hit.start <= 0) return visible
  let distance = hit.start
  for (let step = 0; step < 8; step++) {
    const point = Ray.getPoint(ray, distance)
    const location = Cartographic.fromCartesian(point)
    if (!location) break
    const height = sample(CesiumMath.toDegrees(location.longitude), CesiumMath.toDegrees(location.latitude))
    if (height === undefined || !Number.isFinite(height)) break
    const error = location.height - height
    if (Math.abs(error) < .01) {
      return visible && Cartesian3.distanceSquared(ray.origin, visible) <= distance * distance ? visible : point
    }
    // 按当地法线修正射线距离。近地平线、越界或不收敛时不推算命中。
    const normal = earth.geodeticSurfaceNormalCartographic(location)
    const slope = Cartesian3.dot(ray.direction, normal)
    if (slope > -.01) break
    distance -= error / slope
    if (distance <= 0 || distance >= hit.stop) break
  }
  return visible
}
