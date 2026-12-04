#!/usr/bin/env node
import { createHash } from 'node:crypto'
import { readFile, writeFile } from 'node:fs/promises'
import * as three from '../services/is3-web/node_modules/three/build/three.module.js'
import { FBXLoader } from '../services/is3-web/node_modules/three/examples/jsm/loaders/FBXLoader.js'
import { GLTFExporter } from '../services/is3-web/node_modules/three/examples/jsm/exporters/GLTFExporter.js'
import { normalizeModelToYUpMeters, parseFbxGlobalSettings } from '../services/is3-web/src/views/scenes/modelNormalization.ts'

const [source, output, ...objectIds] = process.argv.slice(2)
if (!source || !output || !objectIds.length) {
  throw new Error('用法：node scripts/prepare-case-guide-model.mjs 原始FBX 输出.gltf 构件编号...')
}

globalThis.FileReader = class {
  readAsDataURL(blob) {
    blob.arrayBuffer().then(bytes => {
      this.result = 'data:' + blob.type + ';base64,' + Buffer.from(bytes).toString('base64')
      this.onloadend()
    })
  }
}

const data = await readFile(source)
const bytes = data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength)
const model = normalizeModelToYUpMeters(new FBXLoader().parse(bytes, ''), parseFbxGlobalSettings(bytes), three)
model.updateMatrixWorld(true)
const scene = new three.Scene()
const expected = new Set(objectIds)
const actual = new Set()
let vertices = 0
model.traverse(node => {
  if (!node.isMesh || !expected.has(node.name)) return
  const geometry = node.geometry.clone().applyMatrix4(node.matrixWorld)
  const positions = geometry.getAttribute('position')
  if (positions.count > 65535) throw new Error('登记模型含超过 65535 顶点的构件')
  geometry.setIndex(new three.BufferAttribute(geometry.index
    ? Uint16Array.from(geometry.index.array)
    : Uint16Array.from({ length: positions.count }, (_, index) => index), 1))
  const mesh = new three.Mesh(geometry, node.material)
  mesh.name = node.name
  mesh.userData.objectId = node.name
  scene.add(mesh)
  actual.add(node.name)
  vertices += positions.count
})
if (actual.size !== expected.size) throw new Error('FBX 缺少登记构件')
const outputModel = await new GLTFExporter().parseAsync(scene, { binary: false })
const extent = new three.Box3().setFromObject(scene)
outputModel.asset.extras = {
  sourceSha256: createHash('sha256').update(data).digest('hex'),
  normalizedBounds: { min: extent.min.toArray(), max: extent.max.toArray() },
}
await writeFile(output, JSON.stringify(outputModel) + '\n')
console.log('模型构件与点位', actual.size, '顶点', vertices, '范围', outputModel.asset.extras.normalizedBounds)
