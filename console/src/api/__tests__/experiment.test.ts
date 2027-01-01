import { expect, it } from 'vitest';
import * as legacy from '../experiment';

it('旧实验客户端只导出读取，关闭版本开关不能恢复写入', () => {
  expect(Object.keys(legacy)).toEqual(['getExperiment']);
});
