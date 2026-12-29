import { defineConfig } from '@playwright/test';
import { browserProjects } from './playwright.browsers';

const baseURL = 'http://127.0.0.1:4187';
export default defineConfig({
  testDir: './e2e-personal',
  fullyParallel: true,
  retries: 0,
  use: { baseURL, trace: 'off' },
  projects: browserProjects,
  webServer: {
    command:
      'vite build --outDir .vite/personal --emptyOutDir && vite preview --outDir .vite/personal --host 127.0.0.1 --port 4187 --strictPort',
    env: {
      CONSOLE_ISOLATED: 'true',
      VITE_AUTH_MODE: 'oidc',
      VITE_CASDOOR_ISSUER: 'http://127.0.0.1:4197',
      VITE_CASDOOR_CLIENT_ID: 'personal-fixture-org-test',
      VITE_CASDOOR_ORGANIZATION: 'test',
      VITE_CONSOLE_FEATURES:
        'personal,personal-sessions,personal-search,personal-suggestions,personal-images',
    },
    url: baseURL + '/login',
    reuseExistingServer: false,
    timeout: 120000,
  },
});
