const { chromium, expect } = require(
  process.cwd() + "/node_modules/@playwright/test",
);
const baseURL = "http://127.0.0.1:" + process.env.UI_PORT;
(async () => {
  const b = await chromium.launch();
  const p = await b.newPage({ baseURL });
  const requests = [];
  try {
    p.on("response", (r) => {
      let path = new URL(r.url()).pathname;
      if (path.startsWith("/api/"))
        requests.push([path, r.request().method(), r.status()]);
    });
    p.setDefaultTimeout(12000);
    await p.addInitScript(() => {
      localStorage.setItem("recsys_token", "isolated-business");
      localStorage.setItem("recsys_username", "lab");
      localStorage.setItem("recsys_roles", '["ADMIN"]');
    });
    const ok = async () =>
      p.locator(".ant-popconfirm .ant-btn-primary").click();
    const tag = async (category) => {
      await p.getByRole("combobox", { name: "兴趣类目" }).fill(category);
      await p.keyboard.press("Enter");
      await p.keyboard.press("Escape");
      await p.getByRole("button", { name: "预览差异" }).click();
      await p.getByText(/修改后 ·/).waitFor();
    };
    const save = async () => {
      await p.getByRole("button", { name: /保\s*存/ }).click();
      await ok();
    };
    await p.goto("/user-interests");
    expect(
      (await (await p.request.get("/api/console/access")).json()).scope,
    ).toBe("lab");
    await p.getByText(/当前 v/).waitFor();
    await tag("剧情");
    const snap = await (
      await p.request.get("/api/user/1/interest-commands")
    ).json();
    const url = "/api/user/1/interest-commands/" + crypto.randomUUID();
    const data = {
      action: "INTERESTS",
      resourceId: "1",
      expectedVersion: snap.version,
      categories: ["科幻", "历史" + snap.version],
    };
    expect((await p.request.put(url, { data })).status()).toBe(200);
    expect((await p.request.put(url, { data })).status()).toBe(200);
    expect(
      (
        await p.request.put(url, { data: { ...data, categories: [] } })
      ).status(),
    ).toBe(409);
    await save();
    await p.getByText(/已保留草稿/).waitFor();
    await p.screenshot({ path: process.env.E + "/shots/conflict.png" });
    await p.getByText("按当前版本重新预览").click();
    await p.getByRole("button", { name: "预览差异" }).click();
    await p.getByText(/修改后 ·/).waitFor();
    await save();
    await p.getByText(/已保存并回读/).waitFor();
    expect(
      (await (await p.request.get("/api/user/1/interest-commands")).json())
        .categories,
    ).toEqual(["科幻", "剧情"]);
    await p.goto("/items");
    const check = async (ref) => {
      await p.getByLabel("批准批次").fill(ref);
      await p.getByText("预检 / 查询进度").click();
    };
    await check("invalid");
    await p.getByText(/第 2 行/).waitFor();
    await check("approved-01");
    await p.getByText("确认导入首行", { exact: true }).click();
    await ok();
    await p.getByText(/已完成 1\/2/).waitFor();
    await p.reload();
    await p.getByText(/我的近期回执/).click();
    await p.getByText("查询批次").first().click();
    await p.getByText("预检 / 查询进度").click();
    await p.getByText("继续下一行", { exact: true }).click();
    await ok();
    await p.getByText(/已完成 2\/2/).waitFor();
    await p.screenshot({ path: process.env.E + "/shots/resume.png" });
    await p.goto("/items/501");
    for (let action of ["上架", "下架"]) {
      await p
        .getByRole("button", {
          name: action === "上架" ? /上\s*架/ : /下\s*架/,
        })
        .click();
      await ok();
      await p
        .locator(".ant-descriptions")
        .getByText(action, { exact: true })
        .waitFor();
    }
    await p.goto("/audit");
    await p
      .getByText("WITHDRAW", { exact: true })
      .filter({ visible: true })
      .waitFor();
    expect(
      requests.filter(([path]) =>
        /^\/api\/(feed|recommend|behavior)/.test(path),
      ),
    ).toEqual([]);
    console.log("completed");
  } finally {
    console.log(requests);
    await b.close();
  }
})().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
