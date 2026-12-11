import vue from '@vitejs/plugin-vue'
import { defineConfig } from 'vite'
import { viteStaticCopy } from 'vite-plugin-static-copy'

export default defineConfig({
  define: { CESIUM_BASE_URL: JSON.stringify('/assets/cesium/') },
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
