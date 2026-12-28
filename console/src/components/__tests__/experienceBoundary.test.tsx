import { StrictMode, useEffect } from 'react';
import { cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { experienceSnapshot, visitExperience, routeReady } from '../../api/experience';
import { revokeExposureSession } from '../../exposure/identity';
import ErrorBoundary from '../ErrorBoundary';

afterEach(() => {
  cleanup();
  revokeExposureSession();
  vi.restoreAllMocks();
});

it('StrictMode 重挂仍只记录一次路由就绪，渲染异常只留下类型和模板', () => {
  const hidden = 'private-field-8778';
  function Ready() {
    useEffect(() => routeReady('/reports/ad-report'), []);
    return null;
  }
  function Broken(): never {
    throw new Error(hidden);
  }
  vi.spyOn(console, 'error').mockImplementation(() => undefined);
  visitExperience('/recommend', true);
  visitExperience('/reports/ad-report', true);
  const view = render(
    <StrictMode>
      <Ready />
    </StrictMode>,
  );
  expect(experienceSnapshot().samples.map((s) => s.metric)).toEqual(['navigation']);
  view.rerender(
    <StrictMode>
      <ErrorBoundary>
        <Broken />
      </ErrorBoundary>
    </StrictMode>,
  );
  expect(screen.getByRole('alert')).toHaveTextContent('页面渲染出错了');
  const { samples } = experienceSnapshot();
  expect(samples.filter((s) => s.metric === 'renderError')).toEqual([
    {
      metric: 'renderError',
      routeTemplate: '/reports/:category',
      deviceClass: 'desktop',
      valueBucket: 'error',
      resultClass: 'render',
    },
  ]);
  expect(JSON.stringify(samples)).not.toContain(hidden);
});
