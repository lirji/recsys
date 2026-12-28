import { useLayoutEffect, useMemo, useRef, useState } from 'react';
import ReactEChartsCore from 'echarts-for-react/esm/core';
import { Alert, Button } from 'antd';
import { DownloadOutlined } from '@ant-design/icons';
import { ECHARTS_THEME, chartEngine } from './echartsTheme';
import { downloadDataUrl } from '../../utils/download';
import { usePrefersReducedMotion } from '../../hooks/usePrefersReducedMotion';
import { LAYOUT } from '../../theme/tokens';

const canvas = { renderer: 'canvas' } as const;
// 初次通知也可能是一次真实的布局变化。只在实际尺寸不同时重排，避免中断入场动画。
function fitChart(chart: ReturnType<ReactEChartsCore['getEchartsInstance']>) {
  if (chart.isDisposed()) return false;
  const { clientWidth: width, clientHeight: height } = chart.getDom();
  if (!width || !height) return false;
  if (chart.getWidth() !== width || chart.getHeight() !== height) {
    chart.resize({ width, height, animation: { duration: 0 } });
  }
  return true;
}

export default function ChartFrame({
  option,
  height = 320,
  fileName = 'chart.png',
  onEvents,
}: {
  option: Record<string, unknown>;
  height?: number;
  fileName?: string;
  onEvents?: Record<string, (...args: unknown[]) => void>;
}) {
  const ref = useRef<ReactEChartsCore>(null);
  const [ready, setReady] = useState(false);
  const [failed, setFailed] = useState(false);
  const reduce = usePrefersReducedMotion();
  useLayoutEffect(() => {
    if (!ready || typeof ResizeObserver === 'undefined') return;
    const chart = ref.current?.getEchartsInstance();
    if (!chart || chart.isDisposed()) return;
    const observer = new ResizeObserver(() => fitChart(chart));
    observer.observe(chart.getDom());
    fitChart(chart);
    return () => observer.disconnect();
  }, [ready]);
  const config = useMemo(() => {
    const legend = option.legend;
    return {
      ...option,
      // 给导出按钮保留独立位置，窄屏长图例可逐页查看。
      ...(legend && typeof legend === 'object'
        ? { legend: { type: 'scroll', left: 0, right: LAYOUT.touch, ...legend } }
        : {}),
      ...(reduce ? { animation: false, animationDuration: 0, animationDurationUpdate: 0 } : {}),
    };
  }, [option, reduce]);
  const exportPng = () => {
    try {
      const inst = ref.current?.getEchartsInstance();
      if (!inst || !fitChart(inst)) {
        setFailed(true);
        return;
      }
      const payload = inst.getDataURL({ type: 'png', pixelRatio: 2, backgroundColor: '#fff' });
      if (!payload?.startsWith('data:image/png')) {
        setFailed(true);
        return;
      }
      downloadDataUrl(fileName, payload);
      setFailed(false);
    } catch {
      setFailed(true);
    }
  };
  return (
    <div className="chart-frame" data-chart={fileName}>
      <Button
        className="chart-download"
        size="small"
        type="text"
        icon={<DownloadOutlined />}
        onClick={exportPng}
        disabled={!ready}
        title="导出 PNG"
        aria-label="导出 PNG"
      />
      <ReactEChartsCore
        ref={ref}
        echarts={chartEngine}
        option={config}
        opts={canvas}
        autoResize={typeof ResizeObserver === 'undefined'}
        theme={ECHARTS_THEME}
        onChartReady={() => setReady(true)}
        style={{ height }}
        notMerge
        lazyUpdate
        onEvents={onEvents}
      />
      {failed && <Alert type="warning" message="图表未能导出，请在图表显示后重试。" />}
    </div>
  );
}
