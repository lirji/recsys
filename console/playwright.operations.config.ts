import { defineConfig } from '@playwright/test';
import { browserProjects } from './playwright.browsers';
const baseURL = 'http://127.0.0.1:4198';
export default defineConfig({
  testDir: './e2e-operations',
  timeout: 90000,
  outputDir: '.vite/operations-results',
  projects: browserProjects,
  use: { baseURL, trace: 'retain-on-failure', contextOptions: { reducedMotion: 'reduce' } },
  webServer: {
    command: 'vite --host 127.0.0.1 --port 4198 --strictPort',
    env: {
      CONSOLE_ISOLATED: 'true',
      VITE_AUTH_MODE: 'legacy',
      VITE_CONSOLE_FEATURES:
        'operations,operation-writes,experiment-versions,recall-decision,registry',
    },
    url: baseURL + '/login',
    reuseExistingServer: false,
  },
});
