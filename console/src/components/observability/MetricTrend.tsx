import { ACCENTS, BRAND } from '../../theme/tokens';
import type { Point } from '../../api/series';

/** 位置按时间戳计算，空点不连线。表格提供相同的数值和可聚焦操作。 */
export default function MetricTrend({
  points,
  label,
  gapMs,
  fromMs,
  toMs,
  format = String,
  releases = [],
  selected,
  onSelect,
}: {
  points: Point[];
  label: string;
  gapMs: number;
  fromMs: number;
  toMs: number;
  format?: (n: number) => string;
  releases?: { atMs: number; version: string }[];
  selected?: number;
  onSelect?: (atMs: number) => void;
}) {
  const available = points.filter((p) => p.value != null);
  if (!available.length) return <span className="action-note">窗口内暂无有效数值</span>;
  const maximum = Math.max(...available.map((p) => p.value!));
  const x = (t: number) => 8 + (784 * (t - fromMs)) / Math.max(1, toMs - fromMs);
  const y = (n: number) => 122 - (maximum > 0 ? 110 * (n / maximum) : 0);
  let path = '';
  let previous: number | undefined;
  for (const p of points) {
    if (p.value === null) {
      previous = undefined;
      continue;
    }
    path +=
      (previous === undefined || p.atMs - previous > gapMs ? 'M' : 'L') +
      x(p.atMs) +
      ' ' +
      y(p.value) +
      ' ';
    previous = p.atMs;
  }
  const active = points.find((p) => p.atMs === selected);
  return (
    <div className="metric-trend">
      <div className="obs-line">
        <strong>{label}</strong>
        <span>峰值 {format(maximum)}</span>
        {active && (
          <span role="status">
            选中 {new Date(active.atMs).toLocaleString()} ·{' '}
            {active.value === null ? '缺测' : format(active.value)}
          </span>
        )}
      </div>
      <svg
        role="img"
        aria-label={`${label} 趋势，${available.length} 个有效点，缺测时断开`}
        viewBox="0 0 800 136"
        preserveAspectRatio="none"
      >
        {[12, 67, 122].map((h) => (
          <line
            key={h}
            x1={8}
            x2={792}
            y1={h}
            y2={h}
            stroke="var(--divider)"
            vectorEffect="non-scaling-stroke"
          />
        ))}
        {releases.map((r, i) => (
          <line
            key={i}
            x1={x(r.atMs)}
            x2={x(r.atMs)}
            y1={3}
            y2={132}
            strokeDasharray="4 3"
            stroke={ACCENTS.rerank}
            strokeWidth={2}
            vectorEffect="non-scaling-stroke"
          >
            <title>{r.version}</title>
          </line>
        ))}
        <path
          d={path}
          fill="none"
          stroke={BRAND}
          strokeWidth={2}
          strokeLinejoin="round"
          vectorEffect="non-scaling-stroke"
        />
        {active && (
          <line
            x1={x(active.atMs)}
            x2={x(active.atMs)}
            y1={3}
            y2={132}
            stroke={BRAND}
            strokeWidth={2}
            vectorEffect="non-scaling-stroke"
          />
        )}
        {available.map(({ atMs, value }) => (
          <circle
            key={atMs}
            cx={x(atMs)}
            cy={y(value!)}
            r={atMs === selected ? 6 : available.length < 40 ? 4 : 2}
            fill={BRAND}
          />
        ))}
        {onSelect &&
          points.map(({ atMs, value }, i) => {
            const start = i ? (x(points[i - 1].atMs) + x(atMs)) / 2 : 0;
            const end = i < points.length - 1 ? (x(points[i + 1].atMs) + x(atMs)) / 2 : 800;
            return (
              <rect
                key={atMs}
                className="metric-target"
                x={start}
                y={0}
                height={136}
                width={end - start}
                fill="transparent"
                onClick={() => onSelect(atMs)}
              >
                <title>
                  {new Date(atMs).toLocaleString()} · {value === null ? '缺测' : format(value)}
                </title>
              </rect>
            );
          })}
      </svg>
      <div className="debug-snapshot">
        <time>{new Date(fromMs).toLocaleString()}</time>
        <time>{new Date(toMs).toLocaleString()}</time>
      </div>
    </div>
  );
}
