// @vitest-environment node
import { afterEach, expect, it, vi } from 'vitest';
import { resolveConfig } from 'vite';

afterEach(() => vi.unstubAllEnvs());

const options = { logLevel: 'silent', envFile: false } as const;

it('独立开发保留 Vite 默认端口，注册端口从源配置和编译配置都可读', async () => {
  vi.stubEnv('RECSYS_UI_PORT', undefined);
  expect((await resolveConfig(options, 'serve')).server).toMatchObject({
    port: 5173,
    strictPort: false,
  });
  vi.stubEnv('RECSYS_UI_PORT', ' 9095 ');
  for (const configFile of ['vite.config.ts', 'vite.config.js']) {
    const { server } = await resolveConfig({ ...options, configFile }, 'serve');
    expect(server).toMatchObject({ port: 9095, strictPort: true });
  }
});

it('隔离验收显式传入的端口优先于注册表', async () => {
  vi.stubEnv('RECSYS_UI_PORT', '9095');
  const { server } = await resolveConfig({ ...options, server: { port: 4186 } }, 'serve');
  expect(server).toMatchObject({ port: 4186, strictPort: true });
});

it('端口配置错误只阻止开发服务，不阻止构建与静态预览', async () => {
  for (const port of ['0', '65536', '9.5', '1e3', 'text']) {
    vi.stubEnv('RECSYS_UI_PORT', port);
    await expect(resolveConfig(options, 'serve')).rejects.toThrow('RECSYS_UI_PORT');
  }
  const build = await resolveConfig(options, 'build');
  expect(build.build.outDir).toBe('dist');
  const preview = await resolveConfig(options, 'serve', 'production', 'production', true);
  expect(preview.preview.port).toBe(4173);
});
