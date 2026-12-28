import { expect, it } from 'vitest';
import { consoleFeatures } from '../features';

it('未配置、通配符或孤立写键都不启用可选能力', () => {
  for (const input of [
    '',
    '*',
    'true',
    'catalog-writes,experiment-commands,incident-actions,experience-send',
  ]) {
    expect(Object.values(consoleFeatures(input)).filter(Boolean)).toEqual([]);
  }
});
it('只读与写分开控制，启用历史不放开写', () => {
  const read = consoleFeatures(
    'experiment-history, experiment-versions,incidents,catalog-commands',
  );
  expect(read).toMatchObject({
    experimentHistory: true,
    experimentVersions: true,
    experimentCommands: false,
    incidents: true,
    incidentActions: false,
    catalogCommands: true,
    catalogWrites: false,
  });
  expect(
    consoleFeatures(
      'incidents,incident-actions,catalog-commands,catalog-writes,experiment-versions,experiment-commands',
    ),
  ).toMatchObject({ incidentActions: true, catalogWrites: true, experimentCommands: true });
});
it('采集、统计读取、带合法构建号与采样率的传输各自独立', () => {
  for (const value of ['-1', '0', '1.01', 'Infinity', '0x01', '1e-2', '', '1%'])
    expect(consoleFeatures('experience-send', 'release.4', value).experienceSend).toBe(false);
  expect(consoleFeatures('experience-send', 'bad/path', '1').experienceSend).toBe(false);
  expect(consoleFeatures('vitals,experience-read', 'build2', '1').experienceSend).toBe(false);
  expect(consoleFeatures('experience-send', 'build_3', '0.25')).toMatchObject({
    sampleRate: 0.25,
    experienceSend: true,
    vitals: false,
    experienceRead: false,
  });
});
