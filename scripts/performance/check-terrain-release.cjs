// 在真实引擎上触发地形和影像的两条提前返回分支，检查未遍历的兄弟瓦片能否释放。
const assert = require('node:assert/strict')
const { createRequire } = require('node:module')
const { dirname, join } = require('node:path')
const { pathToFileURL } = require('node:url')
const { setImmediate: nextTurn } = require('node:timers/promises')

const web = createRequire(join(__dirname, '../../services/is3-web/package.json'))
const engine = createRequire(web.resolve('cesium/package.json')).resolve('@cesium/engine/package.json')
const scene = name => import(pathToFileURL(join(dirname(engine), 'Source/Scene', name + '.js')).href)

async function check() {
  assert.ok(global.gc, '请使用 node --expose-gc 运行')
  const [{ default: Provider }, { default: Terrain }, { default: Selection }] = await Promise.all([
    scene('GlobeSurfaceTileProvider'), scene('TerrainState'), scene('TileSelectionResult'),
  ])
  const provider = { quadtree: { _lastSelectionFrameNumber: 8 }, _imageryLayers: [{}] }
  function blocked(kind) {
    const tile = {
      southwestChild: {}, southeastChild: {}, northwestChild: {},
      northeastChild: {
        _lastSelectionResultFrame: 8, _lastSelectionResult: Selection.RENDERED,
        data: kind === '地形' ? { terrainState: Terrain.READY, imagery: [] }
          : { imagery: [{ readyImagery: { imageryLayer: { _layerIndex: 0 } } }] },
      },
    }
    const sibling = new WeakRef(tile.southwestChild)
    assert.equal(Provider.prototype.canRenderWithoutLosingDetail.call(provider, tile), false)
    return sibling
  }
  for (const kind of ['地形', '影像']) {
    const ref = blocked(kind)
    for (let attempt = 0; attempt < 5; attempt++) {
      await nextTurn()
      global.gc()
      if (!ref.deref()) break
    }
    assert.equal(ref.deref(), undefined, kind + '提前返回后仍持有兄弟瓦片')
    console.log(kind + '提前返回后兄弟瓦片已释放')
  }
}

check().catch(error => { console.error(error.message); process.exitCode = 1 })
