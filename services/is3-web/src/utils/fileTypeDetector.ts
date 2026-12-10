import type { components } from '../generated/platform.openapi'

export type ProjectFileCategory = 'all' | 'model' | 'terrain_imagery' | 'gis_vector' | 'tabular_doc' | 'other'
export type UploadKind = components['schemas']['UploadSessionState']['kind']

export interface MediaTypeOption {
  value: string
  labelZh: string
  labelEn: string
  category: Exclude<ProjectFileCategory, 'all'>
  extensions: string[]
}

export const MEDIA_TYPE_OPTIONS: MediaTypeOption[] = [
  { value: 'model/gltf-binary', labelZh: '三维模型 (GLB 二进制)', labelEn: '3D Model (GLB Binary)', category: 'model', extensions: ['.glb'] },
  { value: 'model/gltf+json', labelZh: '三维模型 (glTF / 3D Tiles)', labelEn: '3D Model (glTF / 3D Tiles)', category: 'model', extensions: ['.gltf'] },
  { value: 'application/octet-stream', labelZh: '三维模型 / 二进制数据 (FBX / OBJ / OSGB)', labelEn: '3D Model / Binary (FBX / OBJ / OSGB)', category: 'model', extensions: ['.fbx', '.obj', '.osgb', '.b3dm'] },
  { value: 'application/zip', labelZh: '三维模型包 / 倾斜摄影压缩包 (ZIP)', labelEn: '3D Model / OSGB Archive (ZIP)', category: 'model', extensions: ['.zip'] },
  { value: 'image/tiff', labelZh: '地形高程 / 正射影像 (GeoTIFF)', labelEn: 'Terrain DEM / Ortho (GeoTIFF)', category: 'terrain_imagery', extensions: ['.tif', '.tiff'] },
  { value: 'image/webp', labelZh: '正射影像底图 (WebP)', labelEn: 'Ortho Imagery (WebP)', category: 'terrain_imagery', extensions: ['.webp'] },
  { value: 'image/png', labelZh: '影像图片 (PNG)', labelEn: 'Image (PNG)', category: 'terrain_imagery', extensions: ['.png'] },
  { value: 'image/jpeg', labelZh: '影像图片 (JPEG)', labelEn: 'Image (JPEG)', category: 'terrain_imagery', extensions: ['.jpg', '.jpeg'] },
  { value: 'application/geo+json', labelZh: '空间矢量数据 (GeoJSON)', labelEn: 'Spatial Vector (GeoJSON)', category: 'gis_vector', extensions: ['.geojson'] },
  { value: 'application/json', labelZh: '结构化配置 / 数据 (JSON)', labelEn: 'Structured Config / Data (JSON)', category: 'gis_vector', extensions: ['.json'] },
  { value: 'text/plain', labelZh: '栅格矩阵 / 文本数据 (ASC / TXT)', labelEn: 'Raster Grid / Text (ASC / TXT)', category: 'terrain_imagery', extensions: ['.asc', '.txt'] },
  { value: 'text/csv', labelZh: '表格数据 (CSV)', labelEn: 'Tabular Data (CSV)', category: 'tabular_doc', extensions: ['.csv'] },
  { value: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet', labelZh: 'Excel 工程台账表 (XLSX)', labelEn: 'Excel Spreadsheet (XLSX)', category: 'tabular_doc', extensions: ['.xlsx', '.xls'] },
  { value: 'application/pdf', labelZh: '工程文档 / 图纸 (PDF)', labelEn: 'Engineering Document (PDF)', category: 'tabular_doc', extensions: ['.pdf'] },
]

export interface DetectedFileProfile {
  category: Exclude<ProjectFileCategory, 'all'>
  mediaType: string
  labelZh: string
  labelEn: string
  uploadKind: UploadKind
  isGeoTiff: boolean
  isOsgbZip: boolean
  isTilesetDir: boolean
  shouldUseChunked: boolean
}

const CHUNK_THRESHOLD_BYTES = 5 * 1024 * 1024 // 5 MiB 以上或多文件自动切换分片续传

export function detectFileProfile(files: File[], relativePaths?: string[]): DetectedFileProfile {
  if (!files.length) {
    return {
      category: 'other',
      mediaType: 'application/octet-stream',
      labelZh: '通用文件',
      labelEn: 'General file',
      uploadKind: 'generic',
      isGeoTiff: false,
      isOsgbZip: false,
      isTilesetDir: false,
      shouldUseChunked: false,
    }
  }

  const paths = relativePaths && relativePaths.length === files.length
    ? relativePaths.map(p => p.toLowerCase())
    : files.map(f => f.name.toLowerCase())

  const totalBytes = files.reduce((sum, f) => sum + f.size, 0)
  const multiFile = files.length > 1

  const hasTileset = paths.some(p => p.endsWith('tileset.json'))
  const hasGltf = paths.some(p => p.endsWith('.gltf') || p.endsWith('.glb'))
  const hasTiff = paths.some(p => p.endsWith('.tif') || p.endsWith('.tiff'))
  const primaryName = paths[0] ?? ''
  const isZip = primaryName.endsWith('.zip')
  const isOsgbHint = isZip && (primaryName.includes('osgb') || primaryName.includes('oblique') || primaryName.includes('tilt'))

  if (hasTileset) {
    return {
      category: 'model',
      mediaType: 'application/json',
      labelZh: '3D Tiles 切片模型目录',
      labelEn: '3D Tiles Directory',
      uploadKind: 'tileset_3d',
      isGeoTiff: false,
      isOsgbZip: false,
      isTilesetDir: true,
      shouldUseChunked: true,
    }
  }

  if (hasGltf && multiFile) {
    return {
      category: 'model',
      mediaType: primaryName.endsWith('.glb') ? 'model/gltf-binary' : 'model/gltf+json',
      labelZh: '三维模型与纹理目录 (glTF)',
      labelEn: '3D Model Directory (glTF)',
      uploadKind: 'gltf_bundle',
      isGeoTiff: false,
      isOsgbZip: false,
      isTilesetDir: false,
      shouldUseChunked: true,
    }
  }

  if (hasTiff) {
    const looksDem = primaryName.includes('dem') || primaryName.includes('elev') || primaryName.includes('dsm') || primaryName.includes('dtm')
    return {
      category: 'terrain_imagery',
      mediaType: 'image/tiff',
      labelZh: looksDem ? '数字高程模型 (GeoTIFF DEM)' : '正射影像底图 (GeoTIFF)',
      labelEn: looksDem ? 'Digital Elevation Model (GeoTIFF)' : 'Ortho Imagery (GeoTIFF)',
      uploadKind: looksDem ? 'dem_geotiff' : 'ortho_geotiff',
      isGeoTiff: true,
      isOsgbZip: false,
      isTilesetDir: false,
      shouldUseChunked: multiFile || totalBytes > CHUNK_THRESHOLD_BYTES,
    }
  }

  const matched = MEDIA_TYPE_OPTIONS.find(opt => opt.extensions.some(ext => primaryName.endsWith(ext)))
  if (matched) {
    return {
      category: matched.category,
      mediaType: matched.value,
      labelZh: matched.labelZh,
      labelEn: matched.labelEn,
      uploadKind: matched.category === 'model' && hasGltf ? 'gltf_bundle' : 'generic',
      isGeoTiff: false,
      isOsgbZip: isOsgbHint,
      isTilesetDir: false,
      shouldUseChunked: multiFile || totalBytes > CHUNK_THRESHOLD_BYTES,
    }
  }

  return {
    category: 'other',
    mediaType: files[0].type || 'application/octet-stream',
    labelZh: '通用二进制 / 其他文件',
    labelEn: 'General / Other file',
    uploadKind: 'generic',
    isGeoTiff: false,
    isOsgbZip: false,
    isTilesetDir: false,
    shouldUseChunked: multiFile || totalBytes > CHUNK_THRESHOLD_BYTES,
  }
}

export function classifyAssetRow(row: { assetId?: string; fileName?: string; mediaType?: string }): Exclude<ProjectFileCategory, 'all'> {
  const name = (row.fileName || row.assetId || '').toLowerCase()
  const mime = (row.mediaType || '').toLowerCase()
  if (
    mime.startsWith('model/') ||
    /\.(glb|gltf|fbx|obj|osgb|b3dm)$/.test(name) ||
    name.includes('tileset') ||
    name.includes('3dtiles') ||
    name.includes('model') ||
    name.includes('osgb')
  ) {
    return 'model'
  }
  if (
    mime.startsWith('image/') ||
    /\.(tif|tiff|webp|png|jpg|jpeg|asc)$/.test(name) ||
    name.includes('dem') ||
    name.includes('ortho') ||
    name.includes('aerial') ||
    name.includes('terrain') ||
    name.includes('depth')
  ) {
    return 'terrain_imagery'
  }
  if (mime.includes('json') || /\.(geojson|json|kml|shp)$/.test(name)) {
    return 'gis_vector'
  }
  if (mime.includes('csv') || mime.includes('sheet') || mime.includes('pdf') || /\.(csv|xlsx|xls|pdf|doc|docx|md)$/.test(name)) {
    return 'tabular_doc'
  }
  return 'other'
}
