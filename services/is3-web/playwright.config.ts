import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: './e2e',
  timeout: 90_000,
  reporter: 'line',
  use: {
    baseURL: process.env.IS3_WEB_URL ?? 'http://127.0.0.1:28380',
    channel: 'chrome', viewport: { width: 1440, height: 980 },
    launchOptions: { args: ['--enable-webgl', '--enable-unsafe-swiftshader'] },
  },
})
