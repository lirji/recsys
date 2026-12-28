import { ACCENTS } from '../../theme/tokens';

// axisLine.color 的分段:[结束分位(0..1), 颜色][]。最后一段的分位必须为 1(覆盖满量程)。
export type GaugeBand = [number, string];

// 语义化配色助手 —— 越低越好(如 ECE/PSI):绿→金→红。warnAt/badAt 为「值」,内部换算成分位。
export function lowerBetterBands(
  min: number,
  max: number,
  warnAt: number,
  badAt: number,
): GaugeBand[] {
  const f = (v: number) => Math.min(1, Math.max(0, (v - min) / (max - min || 1)));
  return [
    [f(warnAt), ACCENTS.gsp],
    [f(badAt), ACCENTS.ad],
    [1, ACCENTS.warn],
  ];
}
// 越高越好(如覆盖率):红→金→绿。
export function higherBetterBands(
  min: number,
  max: number,
  warnAt: number,
  goodAt: number,
): GaugeBand[] {
  const f = (v: number) => Math.min(1, Math.max(0, (v - min) / (max - min || 1)));
  return [
    [f(warnAt), ACCENTS.warn],
    [f(goodAt), ACCENTS.ad],
    [1, ACCENTS.gsp],
  ];
}
