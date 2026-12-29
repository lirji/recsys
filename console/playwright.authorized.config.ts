import { defineConfig } from '@playwright/test';

const baseURL = process.env.RX_APP;
if (!baseURL || !/^http:\/\/127\.0\.0\.1:[1-9]\d{1,4}$/.test(baseURL))
  throw new Error('请使用 scripts/test-authorized-flow.py 启动隔离验收');
export default defineConfig({
  testDir: './e2e-authorized',
  outputDir: process.env.RX_DIR + '/browser',
  workers: 1,
  retries: 0,
  timeout: 90000,
  expect: { timeout: 12000 },
  use: {
    baseURL,
    actionTimeout: 12000,
    trace: 'off',
    screenshot: 'off',
    video: 'off',
    browserName: 'chromium',
    launchOptions: {
      args: [
        '--host-resolver-rules=MAP * ~NOTFOUND, EXCLUDE 127.0.0.1',
        '--disable-background-networking',
      ],
    },
  },
});
