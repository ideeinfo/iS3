import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { join } from 'node:path'
import { gunzipSync } from 'node:zlib'
import * as THREE from '../services/is3-web/node_modules/three/build/three.module.js'
import { FBXLoader } from '../services/is3-web/node_modules/three/examples/jsm/loaders/FBXLoader.js'
import { GLTFLoader } from '../services/is3-web/node_modules/three/examples/jsm/loaders/GLTFLoader.js'
import { normalizeModelToYUpMeters, parseFbxGlobalSettings } from '../services/is3-web/src/views/scenes/modelNormalization.ts'

const [source,directory]=process.argv.slice(2)
if (!source || !directory) throw Error('Usage: node scripts/check-model-preview.mjs source.fbx preview-directory')
globalThis.window={innerWidth:1,innerHeight:1}
const hash=bytes=>createHash('sha256').update(bytes).digest('hex')
const buffer=bytes=>bytes.buffer.slice(bytes.byteOffset,bytes.byteOffset+bytes.byteLength)
const raw=await readFile(source), prefix=join(directory,hash(raw))
const receipt=JSON.parse(await readFile(prefix+'.json','utf8')), compressed=await readFile(prefix+'.glb.gz')
assert.equal(hash(compressed),receipt.sha256)
const settings=parseFbxGlobalSettings(buffer(raw))
const fbx=new FBXLoader().parse(buffer(raw),'')
const gltf=await new GLTFLoader().parseAsync(buffer(gunzipSync(compressed)),'')
assert.deepEqual(gltf.parser.json.asset.extras.is3SourceSettings,settings)
function catalog(model, nativeId) {
  const root=normalizeModelToYUpMeters(model,settings,THREE)
  root.updateMatrixWorld(true)
  const rows=new Map(), vertex=new THREE.Vector3()
  root.traverse(mesh=>{
    if (!mesh.isMesh) return
    let node=mesh
    while (node && nativeId(node)==null) node=node.parent
    assert.ok(node,'Missing native FBX selection identity')
    const id=nativeId(node),row=rows.get(id) ?? {triangles:0,bounds:new THREE.Box3()}
    const geo=mesh.geometry,positions=geo.getAttribute('position')
    row.triangles+=(geo.index?.count ?? positions.count)/3
    for(let i=0;i<positions.count;i++) row.bounds.expandByPoint(vertex.fromBufferAttribute(positions,i).applyMatrix4(mesh.matrixWorld))
    rows.set(id,row)
  })
  return rows
}
const original=catalog(fbx,node=>node.ID), preview=catalog(gltf.scene,node=>node.userData.is3SourceNode)
assert.deepEqual(new Set(preview.keys()),new Set(original.keys()))
let triangles=0,maxErrorM=0
for(const [id,part] of original) {
  const got=preview.get(id)
  assert.equal(got.triangles,part.triangles,'Triangle count for '+id)
  triangles+=part.triangles
  maxErrorM=Math.max(maxErrorM,got.bounds.min.distanceTo(part.bounds.min),got.bounds.max.distanceTo(part.bounds.max))
}
assert.ok(maxErrorM<0.001,'Per-component world bounds discrepancy '+maxErrorM+' m')
console.log(JSON.stringify({sourceSha256:hash(raw),sourceBytes:raw.length,transferredBytes:compressed.length,
  components:original.size,triangles,maxBoundsErrorM:maxErrorM}))
