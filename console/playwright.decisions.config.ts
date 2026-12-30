import { defineConfig } from '@playwright/test';
import { browserProjects } from './playwright.browsers';

const baseURL = 'http://127.0.0.1:4187';
export default defineConfig({
  testDir: './e2e-extensions',
  testMatch: '**/decision-isolation.spec.ts',
  projects: browserProjects,
  use: { baseURL, trace: 'retain-on-failure' },
  webServer: {
    command:
      'vite build --outDir .vite/decisions --emptyOutDir && vite preview --outDir .vite/decisions --host 127.0.0.1 --port 4187 --strictPort',
    env: {
      CONSOLE_ISOLATED: 'true',
      VITE_AUTH_MODE: 'legacy',
      VITE_CONSOLE_FEATURES: 'decision-extensions',
    },
    url: baseURL + '/login',
    reuseExistingServer: false,
    timeout: 120000,
  },
});
