import { test, expect, screens } from './fixture';
const owner = '1306381397547552769',
  path = '/advertiser/' + owner;
const uuid = '8c1465f8-0d8c-4f65-8681-60771cd84926',
  now = '1798800000000',
  sha = 'a'.repeat(64);
const access = {
  advertiserId: owner,
  traffic: 'ISOLATED',
  campaignView: true,
  campaignEdit: true,
  financeRead: true,
  financeMake: true,
  financeReview: true,
  conversionView: true,
  simulationView: true,
  simulationRun: true,
};
const pageOf = (...items: unknown[]) => ({ items, nextCursor: null });
const balance = {
  accountId: owner,
  currency: 'CNY',
  traffic: 'ISOLATED',
  version: '3',
  posted: '65.000010',
  available: '50.000010',
  held: '10.000000',
  refunding: '5.000000',
  incoming: '12.000000',
  closedThrough: null,
  creating: true,
  dispatching: true,
  delivering: false,
};
const application = {
  action: 'TOP_UP',
  commandId: uuid,
  amount: '12.000000',
  state: 'REVIEW',
  expectedVersion: '2',
  reasonCode: 'LAB',
  originalRef: null,
  targetCommandId: null,
  conditionSha: sha,
  mine: false,
  submittedMs: now,
  updatedMs: now,
};
test.beforeEach(async ({ page }) => {
  await page.route('**/api' + path + '/operation-access', (r) => r.fulfill({ json: access }));
});
test('越权深链无业务读取', async ({ page }) => {
  await page.route('**/api' + path + '/operation-access', (r) =>
    r.fulfill({ json: { ...access, financeRead: false } }),
  );
  await page.goto(path + '/finance');
  await expect(page.getByText('无法确认当前广告主的操作权限')).toBeVisible();
});
test('资金审批丢响应后按原号恢复，404 不补写', async ({ page }) => {
  let puts = 0,
    key = '',
    found = false;
  await page.route('**/api' + path + '/finance/accounts/' + owner, (r) =>
    r.fulfill({ json: balance }),
  );
  await page.route('**/api' + path + '/finance/commands?*', (r) =>
    r.fulfill({
      json: pageOf(application, { ...application, commandId: uuid.replace('8', '9'), mine: true }),
    }),
  );
  await page.route('**/api' + path + '/finance/commands/*', (r) => {
    const req = r.request(),
      cmd = req.url().split('/').pop()!;
    if (req.method() === 'PUT') {
      puts++;
      key = cmd;
      expect(req.postDataJSON()).toMatchObject({
        accountId: owner,
        amount: application.amount,
        action: 'APPROVE',
        conditionSha: sha,
        targetCommandId: uuid,
        expectedVersion: '3',
      });
      return r.abort();
    }
    expect(cmd).toBe(key);
    return found
      ? r.fulfill({
          json: {
            ...application,
            commandId: key,
            state: 'APPLIED',
            action: 'APPROVE',
            expectedVersion: '3',
            targetCommandId: uuid,
          },
        })
      : r.fulfill({ status: 404, json: {} });
  });
  await page.goto(path + '/finance');
  await expect(page.getByText('本人申请须由其他人复核')).toBeVisible();
  await screens(page, 'pilot-finance');
  await page.getByRole('button', { name: /通\s*过/ }).click();
  await page.getByLabel('原因代码').fill('CHECK');
  await page.getByText('核对信息').click();
  await page.getByText('确认提交').click();
  await expect(page.getByText(/结果待核对，请保留/)).toBeVisible();
  await page.reload();
  await expect(page.getByLabel('命令号', { exact: true })).toHaveValue(key);
  await page.getByText('按原号查询').click();
  await expect(page.getByText(/结果待核对，请保留/)).toBeVisible();
  found = true;
  await page.getByText('按原号查询').click();
  await expect(page.getByText('核对原申请')).toBeVisible();
  expect(puts).toBe(1);
});
test('管理事件只读三阶段，撤权后清空', async ({ page }) => {
  const row = {
    id: uuid,
    sourceLabel: 'abcabcabcabc',
    objective: 'PURCHASE',
    acceptance: 'ACCEPTED',
    attribution: 'MATCHED',
    settlement: 'CHARGED',
    acceptedAt: now,
    occurredAt: now,
  };
  await page.route('**/api' + path + '/conversion-events?*', (r) =>
    r.fulfill({ json: pageOf(row) }),
  );
  await page.route('**/api' + path + '/conversion-events/' + uuid, (r) =>
    r.fulfill({ status: 403, json: {} }),
  );
  await page.goto(path + '/conversions');
  await expect(page.getByText('已扣费')).toBeVisible();
  await screens(page, 'pilot-conversion');
  await page.getByText('核对事件').click();
  await expect(page.getByText('无法确认当前广告主的操作权限')).toBeVisible();
  await expect(page.getByText(uuid)).toHaveCount(0);
});
test('计划到组核验版本、父级与传播阶段', async ({ page }) => {
  const plan = {
    id: '11',
    name: '冬季新片推广',
    revision: '2',
    state: 'PAUSED',
    startMs: now,
    endMs: '1898800000000',
    objective: 'TRAFFIC',
    daily: '200.000000',
  };
  const group = {
    id: '21',
    campaignId: '11',
    name: '周末观影人群',
    state: 'ACTIVE',
    revision: '1',
    startHour: 8,
    endHour: 22,
    bidType: 'CPC',
  };
  const list = (item: object) => ({
    ...pageOf({ item, effective: false, restrictions: ['CAMPAIGN_PAUSED'], allowedActions: [] }),
    version: '4',
    phase: 'EFFECTIVE',
  });
  await page.route('**/api' + path + '/campaigns**', (r) => {
    const u = new URL(r.request().url());
    return r.fulfill({ json: list(u.pathname.includes('groups') ? group : plan) });
  });
  await page.route('**/api' + path + '/groups/21/ads?*', (r) =>
    r.fulfill({ json: { ...pageOf(), version: '5', phase: 'PENDING' } }),
  );
  await page.goto(path + '/campaigns');
  await page.getByText(/冬季新片推广/).click();
  await expect(page.getByText(/继承计划/)).toBeVisible();
  await screens(page, 'pilot-group');
  await page.getByText(/周末观影人群/).click();
  await expect(page.getByText(/目录版本不一致/)).toBeVisible();
  await expect(page.getByText('绑定新广告')).toHaveCount(0);
});
test('受限模拟显示区间和局限，不能写回投放', async ({ page }) => {
  const manifest = {
    id: uuid,
    advertiserId: owner,
    auction: 'CPC_GSP_FEED_V1',
    version: '2',
    campaignId: '11',
    groupId: '21',
    adId: '31',
    objective: 'TRAFFIC',
    audience: sha,
    model: sha,
    features: sha,
    calibration: sha,
    frame: 'WINNERS_ONLY',
    fromMs: now,
    untilMs: '1798900000000',
    expiresMs: '1998900000000',
  };
  const band = { lower: '0', median: '1', upper: '2' };
  const row = {
    id: uuid,
    manifest,
    state: 'SUCCEEDED',
    createdMs: now,
    expired: false,
    input: {
      snapshotSha: sha,
      scenario: { snapshotId: uuid, version: '2', daily: '12', bid: '2', cap: 2, seed: '0' },
    },
    result: {
      snapshotSha: sha,
      mode: 'RESTRICTED_REPLAY',
      limitations: ['WINNERS_ONLY'],
      sampledUnits: 2,
      strata: 1,
      fallbacks: 0,
      missingModels: 0,
      calculatedDailyMicros: '12000000',
      forecast: { wins: '2', reach: '2', clicks: '1', conversions: '0', spendMicros: '1' },
      intervals: {
        repetitions: 200,
        wins: band,
        reach: band,
        clicks: band,
        conversions: band,
        spendMicros: band,
      },
    },
  };
  await page.route('**/api' + path + '/simulations?*', (r) => r.fulfill({ json: pageOf(row) }));
  await page.goto(path + '/simulation');
  await expect(page.getByText(/不能外推总体/)).toBeVisible();
  await screens(page, 'pilot-simulation');
});

test('计划提交固定 owner 与命令头，传播中不显示完成', async ({ page }) => {
  let puts = 0;
  await page.route('**/api' + path + '/campaigns?*', (r) =>
    r.fulfill({ json: { ...pageOf(), version: '0', phase: 'EFFECTIVE' } }),
  );
  await page.route('**/api' + path + '/campaign-commands/*', (r) => {
    const req = r.request(),
      key = req.url().split('/').pop()!;
    if (req.method() === 'PUT') {
      puts++;
      expect(req.headers()['x-catalog-advertiser-id']).toBe(owner);
      expect(req.headers()['x-catalog-command-id']).toBe(key);
      expect(req.postDataJSON()).toMatchObject({
        resourceRef: '21',
        expectedVersion: '0',
        kind: 'CAMPAIGN',
        action: 'CREATE',
        changes: {
          daily: '12.210001',
          timeZone: 'Asia/Shanghai',
          objective: 'TRAFFIC',
          startMs: '1798732800000',
        },
      });
    }
    return r.fulfill({
      status: 202,
      json: {
        commandId: key,
        advertiserId: owner,
        resourceRef: '21',
        kind: 'CAMPAIGN',
        phase: 'PENDING',
        version: '1',
        revision: '1',
      },
    });
  });
  await page.goto(path + '/campaigns');
  await page.getByText('新建计划').click();
  await page.getByLabel('计划编号').fill('21');
  await page.getByLabel('名称', { exact: true }).fill('试点计划');
  await page.getByLabel('日预算（元）').fill('12.210001');
  await page.getByLabel('目标').press('ArrowDown');
  await page.getByText('引流', { exact: true }).click();
  await page.getByLabel(/开始（上海/).fill('2027-01-01 00:00:00');
  await page.getByLabel(/结束（上海/).fill('2027-02-01 00:00:00');
  await page.getByText('核对信息').click();
  await page.getByText('确认提交').click();
  await expect(page.getByText('传播中', { exact: true })).toBeVisible();
  expect(puts).toBe(1);
});
test('按冻结快照提交，启动号等于运行号', async ({ page }) => {
  const m = {
    id: uuid,
    advertiserId: owner,
    auction: 'CPC_GSP_FEED_V1',
    version: '2',
    campaignId: '11',
    groupId: '21',
    adId: '31',
    objective: 'TRAFFIC',
    audience: sha,
    model: sha,
    features: sha,
    calibration: sha,
    frame: 'CENSUS',
    fromMs: now,
    untilMs: '1798900000000',
    expiresMs: '2498900000000',
  };
  await page.route('**/api' + path + '/simulations?*', (r) => r.fulfill({ json: pageOf() }));
  await page.route('**/api' + path + '/simulations/inputs?*', (r) =>
    r.fulfill({ json: pageOf(m) }),
  );
  await page.route('**/api' + path + '/simulation-commands/*', (r) => {
    const req = r.request(),
      key = req.url().split('/').pop()!;
    expect(req.postDataJSON()).toMatchObject({
      action: 'START',
      runId: null,
      scenario: { snapshotId: uuid, version: '2', cap: 3, bid: '0.12', daily: '200', seed: '0' },
    });
    return r.fulfill({
      status: 202,
      json: { commandId: key, runId: key, action: 'START', state: 'QUEUED' },
    });
  });
  await page.goto(path + '/simulation');
  await page.getByText('可用快照').click();
  await page.getByText('启动模拟').click();
  await page.getByLabel(/模拟日预算/).fill('200');
  await page.getByLabel(/CPC 出价/).fill('0.12');
  await page.getByLabel(/单日频控/).fill('3');
  await page.getByLabel('随机种子').fill('0');
  await page.getByText('核对信息').click();
  await page.getByText('确认提交').click();
  await expect(page.getByText('已排队')).toBeVisible();
});
