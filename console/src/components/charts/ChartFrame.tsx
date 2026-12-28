import { useMemo, useRef, useState } from 'react';
import ReactEChartsCore from 'echarts-for-react/esm/core';
import { Alert, Button } from 'antd';
import { DownloadOutlined } from '@ant-design/icons';
import { ECHARTS_THEME, chartEngine } from './echartsTheme';
import { downloadDataUrl } from '../../utils/download';
import { usePrefersReducedMotion } from '../../hooks/usePrefersReducedMotion';
import { LAYOUT } from '../../theme/tokens';

const canvas = { renderer: 'canvas' } as const;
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
      if (!inst || inst.isDisposed() || !inst.getWidth() || !inst.getHeight()) {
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
