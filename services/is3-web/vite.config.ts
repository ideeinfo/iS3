import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'
import { viteStaticCopy } from 'vite-plugin-static-copy'

export default defineConfig({
  define: { CESIUM_BASE_URL: JSON.stringify('/assets/cesium/') },
  // 同步展示的区域回放控件合并传输。三维引擎和地图视图仍按需加载。
  build: { rollupOptions: { output: {
    onlyExplicitManualChunks: true,
    manualChunks(id) {
      if (/\/src\/views\/(?:scenes\/(?:MultiHazardTwinCockpitView|Quad4kSyncWallView|SpatialObjectDetails|SceneLayerProvenance|useFacilityReplay|useSpatialResults|spatialResultGeometry)|iot\/(?:PointDirectory|pointCatalog|measurementPage))\.(vue|ts)(\?|$)/.test(id)) {
        return 'scene-replay'
      }
    },
  } } },
  server: { proxy: {
    '/api/v1': { target: 'http://127.0.0.1:28381' },
    '/poc/v1': { target: 'http://127.0.0.1:28381' },
  } },
  plugins: [vue(), viteStaticCopy({
    targets: ['Assets', 'ThirdParty', 'Widgets', 'Workers'].map(name => ({
      src: `node_modules/cesium/Build/Cesium/${name}`,
      dest: 'assets/cesium',
    })),
  })],
})
