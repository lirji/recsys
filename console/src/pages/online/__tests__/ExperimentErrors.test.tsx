import { render, screen } from '@testing-library/react';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { App } from 'antd';
import { beforeEach, expect, it, vi } from 'vitest';
const mocks = vi.hoisted(() => ({ get: vi.fn(), weight: vi.fn() }));
vi.mock('../../../api/experiment', () => ({
  getExperiment: mocks.get,
  setVariantWeight: mocks.weight,
  clearOverride: vi.fn(),
  setGlobalEnabled: vi.fn(),
  setLayerEnabled: vi.fn(),
}));
vi.mock('../../../components/experiment/abReport', () => ({
  useAbReport: () => ({ isLoading: false, isError: false }),
  variantOnlineStat: vi.fn(),
}));
import ExperimentConsole from '../ExperimentConsole';

beforeEach(() => {
  vi.clearAllMocks();
  Object.defineProperty(window, 'matchMedia', {
    writable: true,
    value: vi.fn().mockImplementation((query) => ({
      matches: false,
      media: query,
      onchange: null,
      addListener: vi.fn(),
      removeListener: vi.fn(),
      addEventListener: vi.fn(),
      removeEventListener: vi.fn(),
      dispatchEvent: vi.fn(),
    })),
  });
  mocks.get.mockResolvedValue({
    staticEnabled: true,
    enabled: true,
    staticLayers: { rank: { salt: 'test', enabled: true, variants: { v1: 50, v2: 50, v3: 0 } } },
    overrides: {},
  });
});
it('旧快照的全部控件只读', async () => {
  const client = new QueryClient({
    defaultOptions: { queries: { retry: false }, mutations: { retry: false } },
  });
  render(
    <App>
      <QueryClientProvider client={client}>
        <ExperimentConsole />
      </QueryClientProvider>
    </App>,
  );
  expect(await screen.findByLabelText('全局实验开关')).toBeDisabled();
  for (const input of screen.getAllByRole('spinbutton')) expect(input).toBeDisabled();
  expect(mocks.weight).not.toHaveBeenCalled();
});
