import type { PlatformClient } from '../../api/platformClient'
import type { FileMeta } from '../projects/projectCatalog'
import { archiveDirectory } from './assetArchive'
import { delimitedRecords } from './registrySource'

export type PreviewFile = Pick<FileMeta, 'assetId' | 'version'> & Partial<FileMeta>
type Kind = 'json' | 'geo' | 'csv' | 'xlsx' | 'text' | 'image' | 'pdf' | 'model' | 'zip' | 'ifc' | 'ascii' | 'tiff' | 'unknown'
export interface PreviewInfo { kind: Kind; size: number; range: string; sha?: string }
type Preview = { kind: 'text' | 'json'; text: string; partial: boolean }
  | { kind: 'table'; columns: string[]; rows: string[][]; partial: boolean; sheet?: string }
  | { kind: 'ifc'; schema: string; rows: string[][]; partial: boolean }
  | { kind: 'zip'; rows: string[][]; count: number }
  | { kind: 'graphic'; blob: Blob; width: number; height: number; extent?: number[] }
  | { kind: 'image' | 'pdf'; blob: Blob }
  | { kind: 'model' | 'unknown' | 'limit' | 'empty' }
export type PreviewResult = Preview
const textLimit = 1024 * 1024
const binaryLimit = 32 * 1024 * 1024
const maxRows = 100, maxColumns = 32

function text(bytes: Uint8Array, partial = false) {
  const encoding = bytes[0] === 0xff && bytes[1] === 0xfe ? 'utf-16le'
    : bytes[0] === 0xfe && bytes[1] === 0xff ? 'utf-16be' : 'utf-8'
  const value = new TextDecoder(encoding, { fatal: true }).decode(bytes, { stream: partial })
  if (/[\u0000-\u0008\u000b\u000e-\u001f\u007f-\u009f]/u.test(value)) throw Error('INVALID_TEXT')
  return value
}

function identify(bytes: Uint8Array, name: string, declared: string): { kind: Kind; mime?: string } {
  const ext = name.toLowerCase().split('.').pop() ?? '', mime = declared.split(';')[0].trim().toLowerCase()
  const sig = String.fromCharCode(...bytes.subarray(0, 24))
  if (sig.startsWith('\x89PNG\r\n\x1a\n')) return { kind:'image',mime:'image/png' }
  if (bytes[0] === 255 && bytes[1] === 216 && bytes[2] === 255) return { kind:'image',mime:'image/jpeg' }
  if (/^GIF8[79]a/.test(sig)) return { kind:'image',mime:'image/gif' }
  if (sig.startsWith('RIFF') && sig.slice(8,12) === 'WEBP') return { kind:'image',mime:'image/webp' }
  if (sig.slice(4,12) === 'ftypavif' || sig.slice(4,12) === 'ftypavis') return { kind:'image',mime:'image/avif' }
  if (sig.startsWith('II*\0') || sig.startsWith('MM\0*')) return { kind:'tiff' }
  if (sig.startsWith('glTF') || sig.startsWith('Kaydara FBX Binary')) return { kind:'model' }
  if (sig.startsWith('%PDF-')) return { kind:'pdf' }
  if (sig.startsWith('PK\x03\x04') || sig.startsWith('PK\x05\x06')) {
    return { kind: ext === 'xlsx' || mime.includes('spreadsheetml') ? 'xlsx' : 'zip' }
  }
  let head: string
  try { head = text(bytes, true).trimStart() } catch { return { kind:'unknown' } }
  if (head.startsWith('ISO-10303-21')) return { kind:'ifc' }
  if (/^ncols\s+\d+/i.test(head)) return { kind:'ascii' }
  if (ext === 'fbx' || ext === 'gltf' || mime.startsWith('model/gltf') || /FBXHeaderExtension\s*:/.test(head)
    || /^\{\s*"asset"\s*:\s*\{[^}]*"version"\s*:\s*"2\.0"/s.test(head)) return { kind:'model' }
  if (ext === 'geojson' || mime === 'application/geo+json') return { kind:'geo' }
  if (ext === 'csv' || ext === 'tsv' || /(?:csv|tab-separated-values)$/.test(mime)) return { kind:'csv' }
  if (ext === 'json' || mime.endsWith('/json') || mime.endsWith('+json') || /^[{[]/.test(head)) return { kind:'json' }
  if (/^(?:txt|md|log|xml|yaml|yml|ini|html|svg)$/.test(ext) || mime.startsWith('text/')
    || mime === 'application/xml') return { kind:'text' }
  if (head.includes('\n') && /^[^\n]*[,\t][^\n]*\r?\n[^\n]*[,\t]/.test(head)) return { kind:'csv' }
  return { kind:'unknown' }
}

async function imageBlob(surface: HTMLCanvasElement) {
  return new Promise<Blob>((resolve, reject) => surface.toBlob(blob => blob ? resolve(blob) : reject(Error('INVALID_IMAGE')), 'image/png'))
}

async function graphic(surface: HTMLCanvasElement, extent?: number[]): Promise<Preview> {
  return { kind:'graphic', blob: await imageBlob(surface), width:surface.width, height:surface.height, extent }
}

export async function loadAssetPreview(api: PlatformClient, file: PreviewFile, signal: AbortSignal,
  update: (info: PreviewInfo) => void): Promise<Preview> {
  const request = (range?: string) => api.readFile(file, signal, range)
  if (file.byteSize === 0) {
    const response = await request()
    if ((await response.arrayBuffer()).byteLength) throw Error('INVALID_SIZE')
    update({ kind:'unknown',size:0,range:'',sha:file.sha256 })
    return { kind:'empty' }
  }
  const first = await request('bytes=0-255')
  const range = first.headers.get('Content-Range') ?? ''
  const match = /^bytes 0-(\d+)\/(\d+)$/.exec(range)
  if (first.status !== 206 || !match) { await first.body?.cancel(); throw Error('INVALID_RANGE') }
  const size = Number(match[2])
  const head = new Uint8Array(await first.arrayBuffer())
  if (!Number.isSafeInteger(size) || size < 1 || head.length !== Math.min(256,size)
    || head.length !== Number(match[1])+1 || (file.byteSize != null && file.byteSize !== size)) throw Error('INVALID_SIZE')
  const format = identify(head, file.fileName ?? String(file.assetId), file.mediaType || first.headers.get('Content-Type') || '')
  let kind = format.kind
  const mime = format.mime
  const info = { kind,size,range,sha:file.sha256 }
  update(info)
  async function read(start: number, end: number) {
    if (start >= 0 && end < head.length) return head.slice(start,end+1)
    const whole = start === 0 && end === size-1
    const response = await request(whole ? undefined : `bytes=${start}-${end}`)
    if (whole ? response.status !== 200 : response.status !== 206 || response.headers.get('Content-Range') !== `bytes ${start}-${end}/${size}`) {
      await response.body?.cancel(); throw Error('INVALID_RANGE')
    }
    const bytes = new Uint8Array(await response.arrayBuffer())
    if (bytes.length !== end-start+1) throw Error('INVALID_SIZE')
    return bytes
  }
  if (kind === 'unknown') return { kind }
  if (kind === 'model') return { kind:size <= 128*1024*1024 ? 'model' : 'limit' }
  if (kind === 'zip') {
    const directory = await archiveDirectory(size, read)
    if (!directory.rows.some(([path]) => path === 'xl/workbook.xml')) return { kind, ...directory }
    kind = 'xlsx'
    info.kind = kind
    update({ ...info })
  }
  const isText = ['json','geo','text','csv','ifc'].includes(kind)
  if (!isText && size > binaryLimit) return { kind:'limit' }
  const partial = isText && size > textLimit
  const bytes = await read(0, partial ? textLimit-1 : size-1)
  if (!info.sha && !partial && crypto.subtle) {
    const digest = await crypto.subtle.digest('SHA-256',bytes)
    update({ ...info,sha:Array.from(new Uint8Array(digest),b=>b.toString(16).padStart(2,'0')).join('') })
  }
  signal.throwIfAborted()
  if (kind === 'image' || kind === 'pdf') return { kind,blob:new Blob([bytes],{type:mime || 'application/pdf'}) }
  if (kind === 'xlsx') {
    const { firstWorksheet } = await import('./registryWorkbook')
    const sheet = firstWorksheet(bytes, maxRows + 1)
    let width = 0
    for (const row of sheet.rows) for (const column of row.cells.keys()) width = Math.min(maxColumns, Math.max(width, column + 1))
    const rows = sheet.rows.map(row=>Array.from({length:width},(_,i)=>row.cells.get(i) ?? ''))
    const hasWideRow = sheet.rows.some(row=>Array.from(row.cells.keys()).some(c=>c>=maxColumns))
    return { kind:'table',columns:rows.shift() ?? [],rows,partial:hasWideRow || sheet.count>maxRows+1,sheet:sheet.name }
  }
  if (kind === 'tiff') {
    const { tiffPreview } = await import('./assetPreviewGraphics')
    const { surface,extent } = await tiffPreview(bytes)
    return graphic(surface,extent)
  }
  const source = text(bytes,partial)
  if (kind === 'ascii') {
    const { asciiPreview } = await import('./assetPreviewGraphics')
    const { surface,extent } = asciiPreview(source)
    return graphic(surface,extent)
  }
  if (kind === 'ifc') {
    const schema = /FILE_SCHEMA\s*\(\s*\(\s*'([^']+)'/i.exec(source)?.[1] ?? ''
    const counts = new Map<string,number>()
    for (const m of source.matchAll(/#\d+\s*=\s*(IFC[A-Z0-9_]+)\s*\(/gi)) counts.set(m[1], (counts.get(m[1]) ?? 0)+1)
    return { kind, schema,rows:Array.from(counts,([type,count])=>[type,String(count)]).sort((a,b)=>Number(b[1])-Number(a[1])),partial }
  }
  if (kind === 'csv') {
    const delimiter = file.fileName?.toLowerCase().endsWith('.tsv') || source.split(/\r?\n/,1)[0].includes('\t') ? '\t' : ','
    const records = delimitedRecords(source,delimiter,maxRows+2,partial)
    const rows = records.slice(0,maxRows+1).map(x=>x.cells.slice(0,maxColumns))
    return { kind:'table',columns:rows.shift() ?? [],rows,partial:partial || records.length>maxRows+1 || records.some(x=>x.cells.length>maxColumns) }
  }
  if ((kind === 'json' || kind === 'geo') && !partial) {
    const value = JSON.parse(source)
    if (value?.asset?.version === '2.0' && (Array.isArray(value.scenes) || Array.isArray(value.meshes))) return { kind:'model' }
    if (['Feature','FeatureCollection','GeometryCollection','Point','MultiPoint','LineString','MultiLineString','Polygon','MultiPolygon'].includes(value?.type)) {
      const { geoPreview } = await import('./assetPreviewGraphics')
      return graphic(geoPreview(value))
    }
    if (kind === 'geo') throw Error('INVALID_GEOMETRY')
    return { kind:'json',text:JSON.stringify(value,null,2),partial:false }
  }
  return { kind:kind==='geo' || kind==='json' ? 'json':'text',text:source,partial }
}
