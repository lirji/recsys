import { expect, test, type Page } from '@playwright/test';

async function session(page: Page) {
  await page.addInitScript(() => {
    localStorage.setItem('recsys_username', 'operator');
    localStorage.setItem('recsys_token', 'isolated');
    localStorage.setItem('recsys_roles', '["ADMIN"]');
  });
  await page.route('**/api/**', (r) =>
    r.fulfill({ status: 503, json: { code: 'SERVICE_UNAVAILABLE' } }),
  );
  await page.route('**/api/user/*/permissions', (r) =>
    r.fulfill({
      json: {
        userId: new URL(r.request().url()).pathname.split('/')[3],
        report: true,
        editInterests: true,
      },
    }),
  );
  await page.route('**/api/console/items?*', (r) => r.fulfill({ json: [] }));
}

const item = {
  itemId: 7,
  score: 1,
  recallFrom: ['HOT'],
  reason: '当前物料',
  exposureId: 'delivery-1',
};

for (const route of ['recommend', 'search']) {
  const scene = route === 'search' ? 'search' : 'feed';
  test(route + ' 回包对象与场景不匹配不显示、不回传', async ({ page }) => {
    await session(page);
    let posts = 0;
    await page.route('**/api/behavior', (r) => {
      posts++;
      return r.fulfill({ json: { ok: true } });
    });
    for (const override of [{ userId: 2 }, { scene: 'wrong' }, { userId: undefined }]) {
      await page.route('**/api/' + route + '?*', (r) =>
        r.fulfill({ json: { userId: 1, scene, items: [item], ...override } }),
      );
      await page.goto('/' + route);
      await expect(page.getByText(/CONSOLE_USER_DATA_UNAVAILABLE/)).toBeVisible();
      await expect(page.getByText(item.reason)).toHaveCount(0);
      await expect(page.getByRole('button', { name: '回传点击' })).toHaveCount(0);
    }
    expect(posts).toBe(0);
  });

  test(route + ' 交付内互斥，返回保留 ACK，未知状态不重发', async ({ page }) => {
    await session(page);
    const posts: unknown[] = [];
    let runs = 0;
    await page.route('**/api/' + route + '?*', (r) =>
      r.fulfill({
        json: {
          userId: 1,
          scene,
          items: [
            { ...item, exposureId: 'delivery-' + ++runs },
            { ...item, itemId: 9007199254740992 },
            { ...item, itemId: 9, exposureId: ' '.repeat(4) },
          ],
        },
      }),
    );
    await page.route('**/api/behavior', async (r) => {
      posts.push(r.request().postDataJSON());
      if (posts.length === 1) return r.fulfill({ json: { ok: false } });
      return r.abort('failed');
    });
    await page.goto('/' + route);
    await expect(page.getByText('标识无效，无法回传')).toHaveCount(2);
    const click = page.getByRole('button', { name: '回传点击' });
    await click.evaluate((el) => {
      (el as HTMLElement).click();
      (el as HTMLElement).click();
    });
    await expect(page.getByText('点击 · 回执未确认')).toBeVisible();
    expect(posts).toEqual([
      expect.objectContaining({
        userId: 1,
        scene,
        itemId: 7,
        action: 'CLICK',
        exposureId: 'delivery-1',
      }),
    ]);
    await page.getByText('核对近期行为').click();
    await expect(page).toHaveURL(/user360\?userId=1$/);
    await page.goBack();
    await expect(click).toBeDisabled();
    expect(runs).toBe(1);
    await page
      .getByRole('button', { name: route === 'search' ? /^搜\s*索$/ : '获取推荐' })
      .first()
      .click();
    await expect(click).toBeEnabled();
    await click.click();
    await expect(page.getByText('点击 · 结果未知，请核对')).toBeVisible();
    await expect(click).toBeDisabled();
    expect(posts).toHaveLength(2);
    expect(posts[1]).toMatchObject({ exposureId: 'delivery-2' });
  });
}

test('额外曝光需确认，取消与更换用户不会写入', async ({ page }) => {
  await session(page);
  const posts: unknown[] = [];
  await page.route('**/api/recommend?*', (r) =>
    r.fulfill({ json: { userId: 1, scene: 'feed', items: [item] } }),
  );
  await page.route('**/api/behavior', (r) => {
    posts.push(r.request().postDataJSON());
    return r.fulfill({ json: { ok: true } });
  });
  await page.goto('/recommend');
  const extra = page.getByRole('button', { name: '额外曝光', exact: true });
  await extra.click();
  await expect(page.getByText(/可能影响统计与归因/)).toBeVisible();
  await page.getByRole('button', { name: /取\s*消/ }).click();
  await page.locator('header input').first().fill('2');
  await page.keyboard.press('Tab');
  await expect(extra).toBeDisabled();
  expect(posts).toEqual([]);
  await page.locator('header input').first().fill('1');
  await page.keyboard.press('Tab');
  await extra.click();
  await page.getByRole('button', { name: '确认额外曝光' }).click();
  await expect(page.getByText('曝光 · 接口已接收')).toBeVisible();
  expect(posts).toEqual([expect.objectContaining({ action: 'IMPRESSION', itemId: 7, userId: 1 })]);
});

test('兴趣保存前核对，回读失败保留草稿且重试只读', async ({ page }) => {
  await session(page);
  let posts = 0,
    gets = 0;
  await page.route('**/api/user/1/interests', (r) => {
    if (r.request().method() === 'POST') {
      posts++;
      return r.fulfill({ json: { userId: 1, ok: true, categories: r.request().postDataJSON() } });
    }
    gets++;
    if (gets === 2) return r.fulfill({ status: 503, json: {} });
    return r.fulfill({
      json: { userId: 1, categories: gets === 1 ? ['Action'] : ['Action', 'Drama'] },
    });
  });
  await page.goto('/user-interests');
  await expect(page.getByRole('heading', { name: /userId=1/ })).toBeVisible();
  const save = page.getByRole('button', { name: /^保\s*存$/ });
  await save.click();
  await expect(page.getByText('兴趣类目没有变化')).toBeVisible();
  expect(posts).toBe(0);
  const input = page.getByRole('combobox', { name: '兴趣类目' });
  await input.fill('Drama');
  await input.press('Enter');
  await input.press('Escape');
  await save.click();
  await expect(page.getByText(/保存已确认。当前值读取失败/)).toBeVisible();
  await expect(page.getByText('本次提交 · Action、Drama')).toBeVisible();
  await expect(save).toBeDisabled();
  await page.getByRole('button', { name: '重新核对' }).click();
  await expect(page.getByText(/保存已确认。当前兴趣与本次提交一致/)).toBeVisible();
  expect(posts).toBe(1);
  expect(gets).toBe(3);
});

test('兴趣错主体拒绝展示，清空需确认且错回执不能提示保存已确认', async ({ page }) => {
  await session(page);
  let posts = 0,
    reads = 0;
  await page.route('**/api/user/1/interests', (r) => {
    if (r.request().method() === 'POST') {
      posts++;
      expect(r.request().postDataJSON()).toEqual([]);
      return r.fulfill({ json: { userId: 2, ok: true, categories: [] } });
    }
    return r.fulfill({
      json:
        ++reads === 1
          ? { userId: 2, categories: ['PRIVATE'] }
          : { userId: 1, categories: ['Drama'] },
    });
  });
  await page.goto('/user-interests');
  await expect(page.getByText(/USER_INTEREST_QUERY_FAILED/)).toBeVisible();
  await expect(page.getByText('PRIVATE')).toHaveCount(0);
  await page.getByRole('button', { name: /重\s*试/ }).click();
  await page.locator('.ant-select-selection-item-remove').click();
  await page.getByRole('button', { name: /^保\s*存$/ }).click();
  await expect(page.getByText('清空用户 1 的全部兴趣？')).toBeVisible();
  expect(posts).toBe(0);
  await page.getByRole('button', { name: '确认清空' }).click();
  await expect(page.getByText(/未取得有效保存回执。当前兴趣与本次提交不同/)).toBeVisible();
  await expect(page.getByText('保存已确认')).toHaveCount(0);
  expect(posts).toBe(1);
});
