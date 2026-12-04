import { readAsciiGrid } from '../../adapters/rasterGrid'

const pixelLimit = 8_000_000
function canvas(width: number, height: number) {
  if (!Number.isSafeInteger(width) || !Number.isSafeInteger(height) || width < 1 || height < 1
    || width * height > pixelLimit || Math.max(width, height) > 16384) throw Error('PREVIEW_LIMIT')
  const result = document.createElement('canvas')
  result.width = width
  result.height = height
  return result
}

function colorValues(surface: HTMLCanvasElement, at: (i: number) => number, missing: number) {
  const context = surface.getContext('2d')!
  const pixels = context.createImageData(surface.width, surface.height)
  let min = Infinity, max = -Infinity
  const count = surface.width * surface.height
  for (let i = 0; i < count; i++) {
    const v = at(i)
    if (Number.isFinite(v) && v !== missing) { min = Math.min(min, v); max = Math.max(max, v) }
  }
  for (let i = 0; i < count; i++) {
    const v = at(i)
    if (!Number.isFinite(v) || v === missing) continue
    const f = (v - min) / (max - min || 1)
    pixels.data[i * 4] = 224 - f * 195
    pixels.data[i * 4 + 1] = 241 - f * 142
    pixels.data[i * 4 + 2] = 224 - f * 105
    pixels.data[i * 4 + 3] = 255
  }
  context.putImageData(pixels, 0, 0)
  return { surface, extent: Number.isFinite(min) ? [min, max] : [] }
}

export function asciiPreview(text: string) {
  const n = (key: string) => Number(text.match(new RegExp('^' + key + '\\s+(\\d+)', 'im'))?.[1])
  const surface = canvas(n('ncols'), n('nrows'))
  const grid = readAsciiGrid(text)
  return colorValues(surface, i => grid.values[i], grid.noData)
}

export async function tiffPreview(bytes: Uint8Array<ArrayBuffer>) {
  const { default: tiff } = await import('three/addons/libs/utif.module.js')
  const pages = tiff.decode(bytes.buffer)
  const page = pages[0]
  const surface = canvas(page?.t256?.[0], page?.t257?.[0])
  if ((page.t277?.[0] ?? 1) > 4 || (page.t258?.[0] ?? 1) > 32) throw Error('PREVIEW_LIMIT')
  tiff.decodeImage(bytes.buffer, page, pages)
  const { data } = page
  const bits = page.t258?.[0]
  if (bits === 32 && (page.t277?.[0] ?? 1) === 1) {
    const view = new DataView(data.buffer, data.byteOffset, data.byteLength)
    const fmt = page.t339?.[0] ?? 1
    const at = (i: number) => fmt === 3 ? view.getFloat32(i * 4, page.isLE)
      : fmt === 2 ? view.getInt32(i * 4, page.isLE) : view.getUint32(i * 4, page.isLE)
    const nodata = page.t42113?.[0]
    return colorValues(surface, at, nodata == null ? NaN : Number(String(nodata).replace(/\0/g, '')))
  }
  const context = surface.getContext('2d')!
  const pixels = context.createImageData(surface.width, surface.height)
  pixels.data.set(tiff.toRGBA8(page))
  context.putImageData(pixels, 0, 0)
  return { surface, extent: [] }
}

type Point = [number, number]
interface Geometry { type?: string; coordinates?: unknown; geometry?: Geometry; features?: Geometry[]; geometries?: Geometry[] }
export function geoPreview(root: Geometry) {
  const paths: { points: Point[]; polygon: boolean }[] = []
  function line(coords: unknown, polygon = false) {
    if (!Array.isArray(coords) || !coords.length) return
    const points = coords.map(p => {
      if (!Array.isArray(p) || !Number.isFinite(p[0]) || !Number.isFinite(p[1])) throw Error('INVALID_GEOMETRY')
      return [p[0], p[1]] as Point
    })
    paths.push({ points, polygon })
  }
  function visit(g: Geometry | undefined) {
    if (!g) return
    const c = g.coordinates
    switch (g.type) {
      case 'FeatureCollection': return g.features?.forEach(visit)
      case 'GeometryCollection': return g.geometries?.forEach(visit)
      case 'Feature': return visit(g.geometry)
      case 'Point': return line([c])
      case 'LineString': return line(c)
      case 'MultiPoint': if (Array.isArray(c)) c.forEach(p => line([p])); return
      case 'MultiLineString': if (Array.isArray(c)) c.forEach(p => line(p)); return
      case 'Polygon': if (Array.isArray(c)) c.forEach(p => line(p,true)); return
      case 'MultiPolygon': if (Array.isArray(c)) c.forEach(poly => poly.forEach((p:unknown) => line(p,true))); return
      default: throw Error('INVALID_GEOMETRY')
    }
  }
  visit(root)
  if (!paths.length) throw Error('EMPTY_GEOMETRY')
  let xmin = Infinity, xmax = -Infinity, ymin = Infinity, ymax = -Infinity
  for (const path of paths) for (const [x,y] of path.points) {
    xmin = Math.min(xmin,x); xmax = Math.max(xmax,x); ymin = Math.min(ymin,y); ymax = Math.max(ymax,y)
  }
  const surface = canvas(720, 460), ctx = surface.getContext('2d')!
  const scale = Math.min(676 / (xmax-xmin || 1), 416 / (ymax-ymin || 1))
  ctx.fillStyle = '#eaf1f4'; ctx.fillRect(0,0,720,460)
  ctx.strokeStyle = '#176983'; ctx.lineWidth = 2
  for (const { points, polygon } of paths) {
    ctx.beginPath()
    for (const [i,[x,y]] of points.entries()) {
      const px = 360 + (x-(xmin+xmax)/2)*scale, py = 230 - (y-(ymin+ymax)/2)*scale
      if (points.length === 1) { ctx.arc(px,py,4,0,Math.PI*2); ctx.fillStyle = '#176983'; ctx.fill() }
      else if (i === 0) ctx.moveTo(px,py)
      else ctx.lineTo(px,py)
    }
    if (polygon) { ctx.closePath(); ctx.fillStyle = 'rgba(36,132,149,.16)'; ctx.fill() }
    ctx.stroke()
  }
  return surface
}
