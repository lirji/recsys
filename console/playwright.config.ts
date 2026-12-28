import { defineConfig } from '@playwright/test';
import { browserProjects } from './playwright.browsers';

export default defineConfig({
  testDir: './e2e',
  fullyParallel: true,
  retries: 0,
  use: { baseURL: 'http://127.0.0.1:4173', trace: 'retain-on-failure' },
  projects: browserProjects,
  webServer: {
    command: 'npm run preview -- --host 127.0.0.1 --port 4173 --strictPort',
    env: { CONSOLE_ISOLATED: 'true' },
    url: 'http://127.0.0.1:4173/login',
    reuseExistingServer: false,
  },
});
