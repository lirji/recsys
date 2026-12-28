import {
  init,
  getInstanceByDom,
  dispose,
  registerTheme,
  use as registerModules,
  format,
} from 'echarts/core';
import {
  BarChart,
  LineChart,
  CustomChart,
  RadarChart,
  FunnelChart,
  GaugeChart,
} from 'echarts/charts';
import {
  GridComponent,
  LegendComponent,
  TooltipComponent,
  MarkLineComponent,
  RadarComponent,
} from 'echarts/components';
import { LabelLayout } from 'echarts/features';
import { CanvasRenderer } from 'echarts/renderers';
import { BRAND, FUNNEL_BG, SURFACE, TEXT, hexOfPreset, rgba } from '../../theme/tokens';

// 图表入口只在图表模块执行。LegendComponent 同时安装普通和滚动图例。
registerModules([
  CanvasRenderer,
  BarChart,
  LineChart,
  CustomChart,
  RadarChart,
  GaugeChart,
  FunnelChart,
  GridComponent,
  RadarComponent,
  LegendComponent,
  TooltipComponent,
  MarkLineComponent,
  LabelLayout,
]);
export const chartEngine = { init, getInstanceByDom, dispose };
export const escapeLabel = (s: string) => format.encodeHTML(s);
export const ECHARTS_THEME = 'recsys';

// 与 channelColors.ts 的 PRESET 顺序一致,让「按系列/类目上色」跨图表、跨页面观感统一。
export const PALETTE = [
  'blue',
  'green',
  'cyan',
  'purple',
  'magenta',
  'geekblue',
  'volcano',
  'gold',
  'lime',
  'orange',
  'red',
].map(hexOfPreset);

const AXIS_LABEL = { color: TEXT.secondary };
const AXIS_LINE = { lineStyle: { color: SURFACE.cardBorder } };

const RECSYS_THEME = {
  color: PALETTE,
  backgroundColor: 'transparent',
  textStyle: {
    fontFamily: "-apple-system, 'PingFang SC', Roboto, sans-serif",
    color: TEXT.secondary,
  },
  title: { textStyle: { color: TEXT.heading } },
  categoryAxis: {
    axisLine: AXIS_LINE,
    axisTick: { show: false },
    axisLabel: AXIS_LABEL,
    splitLine: { show: false },
  },
  valueAxis: {
    axisLine: { show: false },
    axisTick: { show: false },
    axisLabel: AXIS_LABEL,
    splitLine: { lineStyle: { color: SURFACE.cardBorder } },
    nameTextStyle: { color: TEXT.secondary, padding: [0, 0, 0, 4] },
  },
  legend: {
    textStyle: { color: TEXT.secondary },
    icon: 'roundRect',
    itemGap: 16,
    itemWidth: 14,
    itemHeight: 9,
  },
  // 柱子默认最大宽度,避免类目少时柱子过肥;显式渐变 itemStyle 的组件不受影响(只兜底 barMaxWidth)。
  bar: { barMaxWidth: 30 },
  tooltip: {
    confine: true,
    className: 'chart-tooltip',
    backgroundColor: rgba(FUNNEL_BG, 0.92),
    borderColor: rgba('#82a0dc', 0.24),
    borderWidth: 1,
    textStyle: { color: '#e6edf7' },
    extraCssText:
      'backdrop-filter:blur(6px);border-radius:10px;box-shadow:0 8px 28px -6px rgba(8,13,26,0.55);',
    axisPointer: {
      lineStyle: { color: rgba(BRAND, 0.35) },
      crossStyle: { color: rgba(BRAND, 0.35) },
      shadowStyle: { color: rgba(BRAND, 0.06) },
    },
  },
  // 减少动效时由 ChartFrame 直接禁用入场和更新动画。
  animationDuration: 600,
  animationEasing: 'cubicOut',
};

registerTheme(ECHARTS_THEME, RECSYS_THEME);

// 柱状渐变填充:顶部浓、底部淡,给柱子体积感。
export function barGradient(hex: string) {
  return {
    type: 'linear' as const,
    x: 0,
    y: 0,
    x2: 0,
    y2: 1,
    colorStops: [
      { offset: 0, color: rgba(hex, 0.95) },
      { offset: 1, color: rgba(hex, 0.45) },
    ],
  };
}
