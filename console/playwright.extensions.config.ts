import { defineConfig, devices } from '@playwright/test';

const baseURL = 'http://127.0.0.1:4179';

// 生产配置默认关。只在此隔离产物显式开启，全量 API 被用例截获。
export default defineConfig({
  testDir: './e2e-extensions',
  fullyParallel: true,
  retries: 0,
  use: { baseURL, trace: 'retain-on-failure' },
  projects: [{ name: 'chromium', use: { ...devices['Desktop Chrome'] } }],
  webServer: {
    command:
      'vite build --outDir .vite/extensions --emptyOutDir && vite preview --outDir .vite/extensions --host 127.0.0.1 --port 4179 --strictPort',
    env: {
      CONSOLE_ISOLATED: 'true',
      VITE_AUTH_MODE: 'legacy',
      VITE_CONSOLE_FEATURES:
        'traces,series,vitals,experience-read,experience-send,incidents,incident-actions,catalog-commands,catalog-writes,catalog-pages,experiment-history,experiment-versions,experiment-commands',
      VITE_EXPERIENCE_SAMPLE_RATE: '1',
      VITE_CONSOLE_BUILD: 'fixture-v1',
    },
    url: baseURL + '/login',
    reuseExistingServer: false,
    timeout: 120000,
  },
});
