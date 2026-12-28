import { ClientError } from './errors';

/** 服务端扩展契约的最小边界。只投影已验证字段，拒绝把异常页或其他对象当作数据。 */
export function requireData(valid: unknown): asserts valid {
  if (!valid) throw new ClientError('BAD_GATEWAY');
}

export function object(value: unknown): Record<string, unknown> {
  requireData(value && typeof value === 'object' && !Array.isArray(value));
  return value as Record<string, unknown>;
}

export function array(value: unknown, max: number): unknown[] {
  requireData(Array.isArray(value) && value.length <= max);
  return value;
}

export function text(value: unknown, max = 120): string {
  requireData(
    typeof value === 'string' &&
      value.length <= max &&
      value.trim().length > 0 &&
      !/[\p{Cc}\p{Cf}]/u.test(value),
  );
  return value;
}

export function identifier(value: unknown): string {
  const token = text(value);
  requireData(/^[A-Za-z0-9][A-Za-z0-9_.:-]*$/.test(token));
  return token;
}

export function oneOf<const T extends readonly string[]>(value: unknown, options: T): T[number] {
  requireData(typeof value === 'string' && options.includes(value));
  return value;
}

export function bool(value: unknown): boolean {
  requireData(typeof value === 'boolean');
  return value;
}

export function finite(value: unknown, min = 0, max = Number.MAX_SAFE_INTEGER): number {
  requireData(typeof value === 'number' && Number.isFinite(value) && value >= min && value <= max);
  return value;
}

export function integer(value: unknown, min = 0, max = Number.MAX_SAFE_INTEGER): number {
  const number = finite(value, min, max);
  requireData(Number.isSafeInteger(number));
  return number;
}

export function timestamp(value: unknown): number {
  return integer(value, 0, 8640000000000000);
}

export function cursor(value: unknown): string | null {
  return value == null ? null : text(value, 512);
}

export function validCommandId(value: unknown): value is string {
  return typeof value === 'string' && /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i.test(value);
}

export function distinct<T>(rows: T[], key: (row: T) => string | number) {
  requireData(new Set(rows.map(key)).size === rows.length);
  return rows;
}
