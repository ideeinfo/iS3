import { createHash } from 'node:crypto'
import { mkdir, readFile, rename, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { gzipSync } from 'node:zlib'
import { FBXLoader } from '../services/is3-web/node_modules/three/examples/jsm/loaders/FBXLoader.js'
import { GLTFExporter } from '../services/is3-web/node_modules/three/examples/jsm/exporters/GLTFExporter.js'
import { mergeVertices } from '../services/is3-web/node_modules/three/examples/jsm/utils/BufferGeometryUtils.js'
import { parseFbxGlobalSettings } from '../services/is3-web/src/views/scenes/modelNormalization.ts'

const [source, directory] = process.argv.slice(2)
if (!source || !directory) throw Error('Usage: node scripts/prepare-model-preview.mjs source.fbx preview-directory')
const hash = bytes => createHash('sha256').update(bytes).digest('hex')
const raw = await readFile(source)
const sourceHash = hash(raw)
const bytes = raw.buffer.slice(raw.byteOffset,raw.byteOffset+raw.byteLength)
// The FBX camera importer expects a viewport, even for models viewed with a separate scene camera.
globalThis.window = { innerWidth: 1, innerHeight: 1 }
const model = new FBXLoader().parse(bytes,'')
if (model.animations.length) throw Error('Animated FBX requires the original asset')
const sourceSettings = parseFbxGlobalSettings(bytes)
let meshes = 0, triangles = 0
model.traverse(node => {
  if (node.ID != null) node.userData.is3SourceNode = node.ID
  if (!node.userData.objectId && node.name) node.userData.objectId = node.name
  if (!node.isMesh) return
  if (node.isSkinnedMesh || node.morphTargetInfluences?.length) throw Error('Deformable mesh requires the original asset')
  const g=node.geometry
  if (!g.index) node.geometry=mergeVertices(g,1e-8)
  triangles += (node.geometry.index?.count ?? g.getAttribute('position').count) / 3
  meshes++
})
if (!meshes || !triangles) throw Error('No model geometry')
globalThis.FileReader = class {
  readAsArrayBuffer(blob) { blob.arrayBuffer().then(result=>{this.result=result;this.onloadend()}) }
  readAsDataURL(blob) { blob.arrayBuffer().then(b=>{this.result='data:'+blob.type+';base64,'+Buffer.from(b).toString('base64');this.onloadend()}) }
}
const exporter = new GLTFExporter()
exporter.register(writer => ({ afterParse() { writer.json.asset.extras = { is3SourceSettings:sourceSettings } } }))
const binary = await exporter.parseAsync(model,{ binary:true,onlyVisible:false })
const glb = Buffer.from(binary)
const compressed = gzipSync(glb,{level:9})
if (compressed.length >= raw.length) throw Error('The original is already smaller')
const receipt={sourceSha256:sourceHash,sha256:hash(compressed),bytes:compressed.length,modelBytes:glb.length,meshes,triangles,sourceSettings}
await mkdir(directory,{recursive:true})
const output=join(directory,sourceHash)
await writeFile(output+'.glb.gz.part',compressed)
await rename(output+'.glb.gz.part',output+'.glb.gz')
await writeFile(output+'.json.part',JSON.stringify(receipt)+'\n')
await rename(output+'.json.part',output+'.json')
console.log(JSON.stringify(receipt))
