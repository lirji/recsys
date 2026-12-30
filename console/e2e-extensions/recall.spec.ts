import { test, expect, screens } from './fixture';
test('只读召回仅主动查询，单路失败不比较，撤权后清除旧批次', async ({ page }) => {
  let calls = 0;
  await page.route('**/api/debug/decisions?mode=recall', (r) => {
    expect(r.request().method()).toBe('POST');
    expect(r.request().postData()).toBeFalsy();
    if (++calls === 3) return r.fulfill({ status: 403, json: { code: 'FORBIDDEN' } });
    return r.fulfill({
      json: {
        batch: 'ac1465f8-0d8c-4f65-8681-60771cd84926',
        generation: '8c1465f8-0d8c-4f65-8681-60771cd84926',
        seeds: 3,
        i2i: { status: 'OK', items: ['9007199254740993', '7'] },
        swing: calls === 1 ? { status: 'OK', items: ['7', '8'] } : { status: 'TIMEOUT', items: [] },
      },
    });
  });
  await page.goto('/recall-lab?userId=999');
  const run = page.getByRole('button', { name: '对照两路召回' });
  await expect(run).toBeVisible();
  expect(calls).toBe(0);
  await run.click();
  await expect(page.getByText(/共同命中 1 · ItemCF 独有 1/)).toBeVisible();
  await screens(page, 'recall');
  await run.click();
  await expect(page.getByText(/不比较交集/)).toBeVisible();
  await expect(page.getByText(/9007199254740993/)).toBeVisible();
  await run.click();
  await expect(page.getByText(/未调用旧推荐/)).toBeVisible();
  await expect(page.getByText(/9007199254740993/)).toHaveCount(0);
  expect(calls).toBe(3);
});
