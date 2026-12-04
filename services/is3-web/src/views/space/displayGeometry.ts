interface Gltf {
  nodes: { mesh?: number; translation?: number[]; scale?: number[]; extras?: { objectId?: string } }[]
  meshes: { primitives: { attributes: { POSITION: number }; indices: number }[] }[]
  accessors: { bufferView: number; byteOffset?: number; componentType: number; count: number }[]
  bufferViews: { buffer: number; byteOffset?: number; byteStride?: number }[]
  buffers: { uri: string }[]
}
interface Face { objectId: string; points: string; depth: number }
interface ProjectedPoint { x: number; y: number; depth: number }

export function displayGeometry(model: Gltf, includedIds: readonly string[] = []): Face[] {
  const buffers = model.buffers.map(({ uri }) => {
    if (!uri.startsWith('data:') || !uri.includes(';base64,')) throw new Error('Unsupported glTF buffer')
    return new DataView(Uint8Array.from(atob(uri.slice(uri.indexOf(',') + 1)), value => value.charCodeAt(0)).buffer)
  })
  const faces: { objectId: string; vertices: ProjectedPoint[]; depth: number }[] = []
  for (const node of model.nodes) {
    if (node.mesh === undefined) continue
    const objectId = String(node.extras?.objectId ?? '')
    if (includedIds.length && !includedIds.includes(objectId)) continue
    for (const primitive of model.meshes[node.mesh].primitives) {
      const positions = model.accessors[primitive.attributes.POSITION]
      const indices = model.accessors[primitive.indices]
      const pointsView = model.bufferViews[positions.bufferView]
      const indicesView = model.bufferViews[indices.bufferView]
      const coordinates = buffers[pointsView.buffer]
      const indexBytes = buffers[indicesView.buffer]
      if (positions.componentType !== 5126 || indices.componentType !== 5123) throw new Error('Unsupported glTF accessor')
      const projected = Array.from({ length: positions.count }, (_, index) => {
        const offset = (pointsView.byteOffset ?? 0) + (positions.byteOffset ?? 0) + index * (pointsView.byteStride ?? 12)
        const [x, y, z] = [0, 1, 2].map(axis => coordinates.getFloat32(offset + axis * 4, true)
          * (node.scale?.[axis] ?? 1) + (node.translation?.[axis] ?? 0))
        return { x: x - z * .27, y: x * .14 - y + z * .16, depth: z - x * .2 }
      })
      for (let index = 0; index + 2 < indices.count; index += 3) {
        const start = (indicesView.byteOffset ?? 0) + (indices.byteOffset ?? 0) + index * 2
        const triangle = [0, 2, 4].map(offset => projected[indexBytes.getUint16(start + offset, true)])
        if (triangle.some(point => !point)) throw new Error('Invalid glTF index')
        faces.push({ objectId, vertices: triangle,
          depth: triangle.reduce((depth, point) => depth + point.depth, 0) })
      }
    }
  }
  if (!faces.length) return []
  let minX = Infinity, maxX = -Infinity, minY = Infinity, maxY = -Infinity
  for (const face of faces) {
    for (const { x, y } of face.vertices) {
      if (!Number.isFinite(x) || !Number.isFinite(y)) throw new Error('Invalid glTF position')
      minX = Math.min(minX, x)
      maxX = Math.max(maxX, x)
      minY = Math.min(minY, y)
      maxY = Math.max(maxY, y)
    }
  }
  const width = maxX - minX, height = maxY - minY
  const scale = Math.min(350 / width, 132 / height)
  if (!Number.isFinite(scale)) throw new Error('No visible glTF geometry')
  return faces.sort((a, b) => a.depth - b.depth).map(({ objectId, vertices, depth }) => ({
    objectId,
    points: vertices.map(({ x, y }) =>
      `${205 + (x - minX - width / 2) * scale},${88 + (y - minY - height / 2) * scale}`).join(' '),
    depth,
  }))
}
