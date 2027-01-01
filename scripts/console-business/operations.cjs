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
        localStorage.setItem(
          "recsys_token",
          "fixture." +
            btoa(
              JSON.stringify({
                sub: "isolated-operator",
                iss: "fixture",
                roles: ["ADMIN"],
              }),
            ) +
            ".test",
        );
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
        await p.evaluate(() => window.scrollTo(0, 0));
        await p.waitForTimeout(350);
        await p.screenshot({
          fullPage: true,
          path: process.env.E + "/shots/" + width + "-" + name + ".png",
        });
        const w = await p.evaluate(() => document.documentElement.scrollWidth);
        console.log(width, name, w);
        expect(w).toBe(width);
      };
      try {
        for (const path of [
          "search-ops",
          "strategies",
          "recommendation-quality",
        ]) {
          await p.goto("/" + path);
          if (path === "search-ops") {
            await p.getByRole("button", { name: "宇宙" }).click();
            await expect(p.getByText(/稀有|受限/)).toHaveCount(0);
          }
          if (path === "strategies") {
            await p.getByText("加权", { exact: true }).click();
            await p.getByText("新颖优先", { exact: true }).last().click();
          }
          await p.getByRole("button", { name: "冻结样本预览" }).click();
          await p.getByText("同批预览", { exact: true }).waitFor();
          await shot(path);
          if (path === "search-ops")
            await expect(p.getByText("#101 → #103")).toBeVisible();
          if (path === "strategies") {
            await expect(p.getByText("#102 → #103 → #101")).toBeVisible();
            if (width === 1440) {
              await p.getByLabel("变更原因").fill("隔离验证");
              await p.getByRole("button", { name: "冻结样本预览" }).click();
              await p.getByRole("button", { name: /确认发布/ }).click();
              await p.getByText(/已发布 v1/).waitFor();
              await p.getByRole("button", { name: /v0 · 初始配置/ }).click();
              await p.getByLabel("变更原因").fill("回退验证");
              await p.getByRole("button", { name: "冻结样本预览" }).click();
              await p.getByRole("button", { name: /确认回滚/ }).click();
              await p.getByText(/已发布 v2/).waitFor();
              await shot("rollback");
            }
          }
        }
        expect(
          calls.filter(([path]) =>
            /^\/api\/(recommend|search|feed|behavior|experiment)/.test(path),
          ),
        ).toHaveLength(0);
        expect(calls.filter(([, s]) => s >= 400)).toEqual([]);
        console.log("OK", width);
      } catch (e) {
        console.log(e.message);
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
