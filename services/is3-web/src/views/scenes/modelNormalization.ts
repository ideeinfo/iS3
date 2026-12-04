import type * as ThreeNamespace from 'three'
import type { Box3, Material, Mesh, Object3D, Scene, Vector3 } from 'three'

export type ModelFormat = 'gltf' | 'fbx'

export interface FbxGlobalSettings {
  upAxis: 0 | 1 | 2
  upAxisSign: 1 | -1
  frontAxis: 0 | 1 | 2
  frontAxisSign: 1 | -1
  coordAxis: 0 | 1 | 2
  coordAxisSign: 1 | -1
  unitScaleFactor: number
}

export interface ModelTransformOverride {
  scale?: number
  rotationDeg?: [number, number, number]
  offsetM?: [number, number, number]
}

export interface ColorRule {
  op: '<' | '<=' | '>' | '>='
  threshold: number
  color: string
  labelZh: string
  labelEn: string
  tagType: 'success' | 'primary' | 'warning' | 'danger' | 'info'
}

const DEFAULT_SETTINGS: FbxGlobalSettings = {
  upAxis: 1,
  upAxisSign: 1,
  frontAxis: 2,
  frontAxisSign: 1,
  coordAxis: 0,
  coordAxisSign: 1,
  unitScaleFactor: 100,
}

/**
 * 通过文件魔数与文本头自动识别模型格式，避免按 assetId 硬编码区分 glTF 与 FBX。
 */
export function detectModelFormat(bytes: ArrayBuffer): ModelFormat {
  const view = new Uint8Array(bytes, 0, Math.min(bytes.byteLength, 64))
  if (view.length >= 4 && view[0] === 0x67 && view[1] === 0x6c && view[2] === 0x54 && view[3] === 0x46) {
    return 'gltf' // Binary GLB ("glTF")
  }
  const head = new TextDecoder('latin1').decode(view).trimStart()
  if (head.startsWith('{')) return 'gltf'
  return 'fbx'
}

function clampAxis(value: number, fallback: 0 | 1 | 2): 0 | 1 | 2 {
  return value === 0 || value === 1 || value === 2 ? value : fallback
}

function clampSign(value: number): 1 | -1 {
  return value < 0 ? -1 : 1
}

/**
 * 解析标准 Autodesk FBX（二进制 v7100–7700 或 ASCII）的 GlobalSettings 坐标系与单位元数据。
 */
export function parseFbxGlobalSettings(bytes: ArrayBuffer): FbxGlobalSettings {
  const settings: FbxGlobalSettings = { ...DEFAULT_SETTINGS }
  if (bytes.byteLength < 27) return settings
  const buf = new Uint8Array(bytes)
  const magic = new TextDecoder('latin1').decode(buf.subarray(0, 20))

  if (magic.startsWith('Kaydara FBX Binary')) {
    const view = new DataView(bytes)
    const version = view.getUint32(23, true)
    const is64 = version >= 7500
    const headerSize = is64 ? 25 : 13
    const decoder = new TextDecoder('utf-8')
    const keys = new Set([
      'UpAxis', 'UpAxisSign', 'FrontAxis', 'FrontAxisSign',
      'CoordAxis', 'CoordAxisSign', 'UnitScaleFactor',
    ])

    const readProp = (offset: number): [string | number | null, number] => {
      if (offset >= buf.length) return [null, buf.length]
      const type = String.fromCharCode(buf[offset])
      let pos = offset + 1
      switch (type) {
        case 'S':
        case 'R': {
          if (pos + 4 > buf.length) return [null, buf.length]
          const len = view.getUint32(pos, true)
          pos += 4
          return [decoder.decode(buf.subarray(pos, pos + len)), pos + len]
        }
        case 'I':
          return pos + 4 <= buf.length ? [view.getInt32(pos, true), pos + 4] : [null, buf.length]
        case 'D':
          return pos + 8 <= buf.length ? [view.getFloat64(pos, true), pos + 8] : [null, buf.length]
        case 'F':
          return pos + 4 <= buf.length ? [view.getFloat32(pos, true), pos + 4] : [null, buf.length]
        case 'L':
          return pos + 8 <= buf.length ? [Number(view.getBigInt64(pos, true)), pos + 8] : [null, buf.length]
        case 'Y':
          return pos + 2 <= buf.length ? [view.getInt16(pos, true), pos + 2] : [null, buf.length]
        case 'C':
          return pos + 1 <= buf.length ? [buf[pos], pos + 1] : [null, buf.length]
        default:
          return [null, buf.length]
      }
    }

    const walk = (start: number, end: number) => {
      let offset = start
      while (offset + headerSize <= end) {
        const endOffset = is64 ? Number(view.getBigUint64(offset, true)) : view.getUint32(offset, true)
        if (endOffset === 0 || endOffset > end || endOffset <= offset) break
        const numProps = is64 ? Number(view.getBigUint64(offset + 8, true)) : view.getUint32(offset + 4, true)
        const propLen = is64 ? Number(view.getBigUint64(offset + 16, true)) : view.getUint32(offset + 8, true)
        const nameLen = buf[offset + headerSize - 1]
        const nameStart = offset + headerSize
        const name = decoder.decode(buf.subarray(nameStart, nameStart + nameLen))
        const propsStart = nameStart + nameLen
        const propsEnd = Math.min(endOffset, propsStart + propLen)

        if (name === 'GlobalSettings' || name === 'Properties70') {
          walk(propsEnd, endOffset)
        } else if (name === 'P' && numProps >= 5) {
          let cursor = propsStart
          const values: (string | number | null)[] = []
          for (let i = 0; i < numProps && cursor < propsEnd; i++) {
            const [val, next] = readProp(cursor)
            values.push(val)
            cursor = next
          }
          const key = values[0]
          const val = values[4]
          if (typeof key === 'string' && keys.has(key) && typeof val === 'number' && Number.isFinite(val)) {
            if (key === 'UpAxis') settings.upAxis = clampAxis(val, 1)
            else if (key === 'UpAxisSign') settings.upAxisSign = clampSign(val)
            else if (key === 'FrontAxis') settings.frontAxis = clampAxis(val, 2)
            else if (key === 'FrontAxisSign') settings.frontAxisSign = clampSign(val)
            else if (key === 'CoordAxis') settings.coordAxis = clampAxis(val, 0)
            else if (key === 'CoordAxisSign') settings.coordAxisSign = clampSign(val)
            else if (key === 'UnitScaleFactor' && val > 0) settings.unitScaleFactor = val
          }
        }
        offset = endOffset
      }
    }

    walk(27, buf.length)
    return settings
  }

  // ASCII FBX 头部回退解析（仅扫描前 128 KiB 避免大文件开销）
  const headText = new TextDecoder('utf-8').decode(buf.subarray(0, Math.min(buf.length, 131_072)))
  const readAsciiNumber = (prop: string) => {
    const match = headText.match(new RegExp(`P:\\s*"${prop}"[^\\n]*,\\s*(-?\\d+(?:\\.\\d+)?)`))
    return match ? Number(match[1]) : undefined
  }
  const up = readAsciiNumber('UpAxis')
  if (up !== undefined) settings.upAxis = clampAxis(up, 1)
  const upSign = readAsciiNumber('UpAxisSign')
  if (upSign !== undefined) settings.upAxisSign = clampSign(upSign)
  const unit = readAsciiNumber('UnitScaleFactor')
  if (unit !== undefined && unit > 0) settings.unitScaleFactor = unit
  return settings
}

/**
 * 将任意三维模型归一化至统一右手 Y-Up 米制世界空间（1.0 m = 100 FBX cm）。
 */
export function normalizeModelToYUpMeters(
  root: Object3D,
  settings: FbxGlobalSettings,
  three: typeof ThreeNamespace,
  override?: ModelTransformOverride,
): Object3D {
  const wrapper = new three.Group()
  wrapper.name = 'NormalizedModelLayer'
  wrapper.add(root)

  const scale = override?.scale ?? (settings.unitScaleFactor > 0 ? settings.unitScaleFactor / 100 : 1)
  wrapper.scale.setScalar(scale)

  if (override?.rotationDeg) {
    wrapper.rotation.set(
      three.MathUtils.degToRad(override.rotationDeg[0]),
      three.MathUtils.degToRad(override.rotationDeg[1]),
      three.MathUtils.degToRad(override.rotationDeg[2]),
    )
  } else if (settings.upAxis === 2) {
    wrapper.rotation.x = settings.upAxisSign < 0 ? Math.PI / 2 : -Math.PI / 2
  } else if (settings.upAxis === 0) {
    wrapper.rotation.z = settings.upAxisSign < 0 ? -Math.PI / 2 : Math.PI / 2
  } else if (settings.upAxis === 1 && settings.upAxisSign < 0) {
    wrapper.rotation.x = Math.PI
  }

  if (override?.offsetM) {
    wrapper.position.set(override.offsetM[0], override.offsetM[1], override.offsetM[2])
  }

  wrapper.updateMatrixWorld(true)
  return wrapper
}

/**
 * 通用几何与材质健康修复：
 * 1) 缺失顶点法线时自动补算 computeVertexNormals()；
 * 2) 无纹理纯金属默认 PBR 材质（如 glTF 2.0 缺省 metalness=1）自动转为清晰可读的工程半光材质；
 * 3) 纯黑无纹理材质自动提亮至工程钢灰，避免任意新导入模型呈现纯黑剪影。
 */
export function normalizeMaterialsAndNormals(root: Object3D, three: typeof ThreeNamespace) {
  const repaired = new WeakSet<Material>()
  root.traverse(node => {
    if (!(node as Mesh).isMesh) return
    const mesh = node as Mesh
    if (mesh.geometry && !mesh.geometry.attributes.normal) {
      mesh.geometry.computeVertexNormals()
    }
    const materials = Array.isArray(mesh.material) ? mesh.material : [mesh.material]
    for (const mat of materials) {
      if (!mat || repaired.has(mat)) continue
      repaired.add(mat)
      mat.side = three.DoubleSide
      const std = mat as ThreeNamespace.MeshStandardMaterial
      if (std.isMeshStandardMaterial) {
        if (!std.map && std.metalness >= 0.85) {
          std.metalness = 0.15
          std.roughness = 0.55
          const sum = std.color.r + std.color.g + std.color.b
          if (sum > 2.9 || sum < 0.08) {
            std.color.set('#8fb4cc')
          }
        }
        std.needsUpdate = true
      } else {
        const colored = mat as ThreeNamespace.MeshPhongMaterial
        if (colored.color && !colored.map) {
          const sum = colored.color.r + colored.color.g + colored.color.b
          if (sum < 0.08) {
            colored.color.set('#7f99ad')
            colored.needsUpdate = true
          }
        }
      }
    }
  })
}

/**
 * 三点工程布光，确保 glTF 与 FBX 在深浅双主题下均呈现立体明暗层次。
 */
export function addEngineeringLighting(scene: Scene, three: typeof ThreeNamespace) {
  scene.add(new three.AmbientLight('#dceaf5', 0.85))
  scene.add(new three.HemisphereLight('#eef8ff', '#5b6b7a', 1.25))
  const keyLight = new three.DirectionalLight('#ffffff', 1.45)
  keyLight.position.set(1, 1.8, 1.2)
  scene.add(keyLight)
  const fillLight = new three.DirectionalLight('#b7d8f0', 0.65)
  fillLight.position.set(-1.2, 0.9, -1.0)
  scene.add(fillLight)
}

/**
 * 基于归一化后（Y-Up 米制）总包围盒水平主轴自动计算正向水平 3/4 视角方向。
 */
export function computeUprightViewDirection(
  bounds: Box3,
  three: typeof ThreeNamespace,
  override?: [number, number, number],
): Vector3 {
  if (override) {
    return new three.Vector3(override[0], override[1], override[2]).normalize()
  }
  const size = bounds.getSize(new three.Vector3())
  if (size.x > size.z * 1.55) {
    // 沿 X 轴延展的线状结构（桥梁、隧道、管廊）：正前侧略高位平视全跨
    return new three.Vector3(-0.55, 0.34, 0.76).normalize()
  }
  if (size.z > size.x * 1.55) {
    // 沿 Z 轴延展的线状结构
    return new three.Vector3(0.76, 0.34, -0.55).normalize()
  }
  // 块状建筑/园区/入口结构：标准正向水平 3/4 俯视
  return new three.Vector3(0.58, 0.46, 0.68).normalize()
}

/**
 * 声明式阈值着色规则求值器，替代散落在各页面的手写 if/else 配色逻辑。
 */
export function evaluateColorRules(value: number | null | undefined, rules: readonly ColorRule[]): ColorRule | undefined {
  if (value == null || !Number.isFinite(value)) return undefined
  return rules.find(rule => {
    if (rule.op === '<') return value < rule.threshold
    if (rule.op === '<=') return value <= rule.threshold
    if (rule.op === '>') return value > rule.threshold
    return value >= rule.threshold
  })
}
