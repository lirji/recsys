import { defineConfig } from '@playwright/test';
import { browserProjects } from './playwright.browsers';

const baseURL = 'http://127.0.0.1:4179';

// 生产配置默认关。只在此隔离产物显式开启，只允许隔离样例与测试回环端口。
export default defineConfig({
  testDir: './e2e-extensions',
  testIgnore: '**/decision-isolation.spec.ts',
  fullyParallel: true,
  retries: 0,
  use: { baseURL, trace: 'retain-on-failure' },
  projects: browserProjects,
  webServer: {
    command:
      'vite build --outDir .vite/extensions --emptyOutDir && vite preview --outDir .vite/extensions --host 127.0.0.1 --port 4179 --strictPort',
    env: {
      CONSOLE_ISOLATED: 'true',
      VITE_AUTH_MODE: 'legacy',
      VITE_CONSOLE_FEATURES:
        'data-quality,tuning-history,recall-decision,registry,registry-writes,traces,trace-assistant,trace-evidence,series,vitals,experience-read,experience-send,incidents,incident-actions,catalog-commands,catalog-writes,catalog-pages,ad-reviews,daily-reports,business,experiment-history,experiment-versions,experiment-commands,readiness,job-runs,job-commands,pilot-campaigns,pilot-campaign-writes,pilot-simulation,pilot-simulation-writes,pilot-conversions,pilot-finance,pilot-finance-writes',
      VITE_EXPERIENCE_SAMPLE_RATE: '1',
      VITE_CONSOLE_BUILD: 'fixture-v1',
    },
    url: baseURL + '/login',
    reuseExistingServer: false,
    timeout: 120000,
  },
});
