import { devices } from '@playwright/test';

// 普通开发和 CI 只需 Chromium。路由、加载失败或缓存策略调整时可用同一套场景跨引擎核对。
export const browserProjects = [
  { name: 'chromium', use: { ...devices['Desktop Chrome'] } },
  ...(process.env.CONSOLE_CROSS_BROWSER === '1'
    ? [
        { name: 'firefox', use: { ...devices['Desktop Firefox'] } },
        { name: 'webkit', use: { ...devices['Desktop Safari'] } },
      ]
    : []),
];
