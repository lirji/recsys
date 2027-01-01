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
        await p.goto("/data-quality?q=lab");
        await expect(p.getByText("1.00%", { exact: true })).toBeVisible();
        await expect(p.getByText("0.00%", { exact: true })).toBeVisible();
        await shot("quality");
        await p.getByText("发布巡检与失败作业").click();
        await expect(p.getByText(/^生成记录 /)).toBeVisible();
        await shot("release-list");
        await p.getByText(/^生成记录 /).click();
        await expect(p.getByText(/没有已完成的指标文件/)).toBeVisible();
        await p.getByText("查看生成作业与恢复条件").click();
        await expect(p.getByText("已提交 0 / 1")).toBeVisible();
        await expect(p.getByText("续办", { exact: true })).toHaveCount(0);
        await p.getByText("返回巡检文件").click();
        await p.goBack();
        await p.getByText(/^release-.*csv$/).click();
        await expect(p.getByText("BREACHED").first()).toBeVisible();
        await expect(p.getByText(/排序模型 c{64}/)).toBeVisible();
        await shot("file");
        await p.getByText("查看生成作业与恢复条件").click();
        await expect(p.getByText("告警中", { exact: true })).toBeVisible();
        await p.getByText("核对模型制品").click();
        await expect(p.getByText("rank / c")).toBeVisible();
        await expect(p.getByText("rank / d")).toHaveCount(0);
        await p.getByText("rank / c").click();
        await expect(p.getByText("制品摘要匹配")).toBeVisible();
        await p.getByText("依赖特征 rank / b").click();
        await expect(p.getByText("缺少探针")).toBeVisible();
        await shot("feature");
        await p.goBack();
        await p.goBack();
        await p.goBack();
        await p.getByText("同窗质量事件及处置").click();
        await p.getByRole("button", { name: "查看事件 quality-1" }).click();
        const drawer = p.getByRole("dialog");
        await expect(drawer.getByText("处置与核对")).toBeVisible();
        await shot("incident");
        if (width === 1440) {
          await drawer.getByRole("button", { name: /^认\s*领$/ }).click();
          await drawer.getByRole("button", { name: "确认认领" }).click();
          await expect(drawer).toContainText("未收到可核验的回执");
          await p.reload();
          await p.getByRole("button", { name: "查看事件 quality-1" }).click();
          await expect(drawer).toContainText("未收到可核验的回执");
          await drawer.getByText("按原号核对").click();
          await expect(drawer).toContainText("命令已完成");
          await expect(drawer).toContainText("隔离值班员");
          await shot("receipt");
        }
        await p.keyboard.press("Escape");
        await p.goBack();
        await expect(p.getByText("告警中", { exact: true })).toBeVisible();
        expect(
          calls.filter(([path]) => path.endsWith("/actions")).length,
        ).toBeLessThanOrEqual(1);
      } finally {
        console.log(calls);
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
