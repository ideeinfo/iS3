import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: './e2e',
  timeout: 90_000,
  reporter: 'line',
  use: {
    baseURL: process.env.IS3_WEB_URL ?? 'http://127.0.0.1:28380',
    channel: process.env.IS3_E2E_CHROMIUM === '1' ? undefined : 'chrome',
    ignoreHTTPSErrors: process.env.IS3_E2E_LOCAL_TLS === '1',
    viewport: { width: 1440, height: 980 },
    launchOptions: {
      executablePath: process.env.IS3_E2E_CHROME_BIN,
      args: ['--enable-webgl', '--enable-unsafe-swiftshader'],
    },
  },
})
