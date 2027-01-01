const { chromium, expect } = require(
  process.cwd() + "/node_modules/@playwright/test",
);
(async () => {
  const b = await chromium.launch();
  try {
    for (const width of process.argv.slice(2).length
      ? process.argv.slice(2).map(Number)
      : [390, 767, 768, 991, 992, 1440]) {
      const p = await b.newPage({
        viewport: { width, height: 960 },
        baseURL: "http://127.0.0.1:" + process.env.UI_PORT,
        reducedMotion: "reduce",
      });
      p.setDefaultTimeout(15000);
      await p.addInitScript(() => {
        localStorage.setItem("recsys_token", "isolated-business");
        localStorage.setItem("recsys_username", "lab");
        localStorage.setItem("recsys_roles", '["ADMIN"]');
      });
      const calls = [];
      p.on("response", (r) => {
        let path = new URL(r.url()).pathname;
        if (path.startsWith("/api/")) calls.push([path, r.status()]);
      });
      p.on("pageerror", (e) => console.log("error", e.message));
      const shot = async (name) => {
        await p.waitForTimeout(220);
        await p.screenshot({
          path: process.env.E + "/shots/" + width + "-" + name + ".png",
        });
        const w = await p.evaluate(() => document.documentElement.scrollWidth);
        console.log(width, name, w);
        expect(w).toBe(width);
      };
      const back = async () =>
        p.getByRole("button", { name: "返回上页" }).first().click();
      try {
        await p.goto("/dashboard");
        await p.getByLabel("日期", { exact: true }).fill("2026-12-31");
        await p.getByLabel("场景", { exact: true }).fill("home");
        await p.locator("button[type=submit]:not(.ant-btn-loading)").click();
        await p.locator("text=2026-12-31 · home").first().waitFor();
        await p.getByText("25.00% (1/4)", { exact: true }).first().waitFor();
        await shot("dashboard");
        await p.locator('a[href^="/events?"]:visible').first().click();
        await p.getByRole("button", { name: "下一页" }).click();
        await p.getByText(/第 2 页/).waitFor();
        await shot("events");
        const user = p.locator(
          '[data-row-key="23"] a[href^="/user360"]:visible',
        );
        await user.click();
        await p.getByText("物料 101", { exact: true }).first().waitFor();
        await shot("user360");
        await p.getByText("物料 101", { exact: true }).first().click();
        await p.getByText("同分类物料").waitFor();
        const detailUrl = new URL(p.url());
        for (const [key, value] of [
          ["scene", "home"],
          ["date", "2026-12-31"],
          ["batch", "sample-v1"],
        ])
          expect(detailUrl.searchParams.get(key)).toBe(value);
        await shot("detail");
        await back();
        await p.getByText("物料 101", { exact: true }).first().waitFor();
        await back();
        await expect(user).toBeFocused();
        await expect(user).toBeInViewport();
        await expect(p.getByLabel("场景", { exact: true })).toHaveValue("home");
        await back();
        await expect(
          p.locator('a[href^="/events?"]:visible').first(),
        ).toBeFocused();
        for (const [path, key] of [
          ["items", "星河探险"],
          ["users", "同"],
          ["audit", "ad-001"],
          ["overview", "运行摘要"],
          ["user-interests", "当前 v0"],
        ]) {
          await p.goto("/" + path);
          if (path === "users")
            await p.locator('a[href^="/user360?"]:visible').first().waitFor();
          else
            await p
              .getByText(key, { exact: false })
              .filter({ visible: true })
              .first()
              .waitFor();
          if (path === "items") {
            await p.getByLabel("批准批次").fill("approved-01");
            await p.getByText("预检 / 查询进度").click();
            await p.getByText(/已完成 0/).waitFor();
          }
          if (path === "user-interests") {
            await p.getByRole("combobox", { name: "兴趣类目" }).fill("剧情");
            await p.keyboard.press("Enter");
            await p.keyboard.press("Escape");
            await p.getByRole("button", { name: "预览差异" }).click();
            await p.getByText(/修改后 ·/).waitFor();
          }
          await shot(path);
        }
        expect(
          calls.filter(([path]) => path.startsWith("/api/feed")),
        ).toHaveLength(0);
        expect(calls.filter(([, s]) => s >= 400)).toEqual([]);
        console.log("OK", width);
      } catch (e) {
        console.log(
          (await p.locator("body").innerText()).slice(-550),
          calls.slice(-12),
        );
        await shot("failure");
        throw e;
      } finally {
        await p.close();
      }
    }
  } finally {
    await b.close();
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
