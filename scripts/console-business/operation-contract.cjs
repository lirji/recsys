// 只允许 test-console-business.sh 创建的回环宿主，事务锁、同号重放和版本回读走真实数据库。
const assert = require("node:assert/strict");
const { randomUUID } = require("node:crypto");
const port = process.env.UI_PORT;
assert.match(port, /^\d+$/);
const base = "http://127.0.0.1:" + port + "/api/console/operations/";
const domain = "search-rules";
async function send(path, payload, method = "POST") {
  const response = await fetch(
    base + path,
    payload
      ? {
          method,
          body: JSON.stringify(payload),
          headers: { "Content-Type": "application/json" },
        }
      : {},
  );
  return {
    status: response.status,
    body: response.ok ? await response.json() : null,
  };
}
async function main() {
  const state = () => send(domain + "?scene=home&batch=ops-home-v1");
  const initial = (await state()).body;
  assert.equal(initial.recent.length, 0);
  assert.deepEqual(
    initial.terms.map((t) => t.word),
    ["宇宙", "生活"],
  );
  const command = {
    scene: "home",
    batch: "ops-home-v1",
    expectedVersion: "0",
    config: { word: "宇宙", kind: "correction", replacement: "太空" },
    reason: "测试",
  };
  const preview = (body) => send(domain + "/preview", body);
  assert.equal((await preview({ ...command, scene: "other" })).status, 400);
  assert.equal(
    (await preview({ ...command, config: { ...command.config, word: "稀有" } }))
      .status,
    400,
  );
  const run = (await preview(command)).body;
  assert.deepEqual(run.before.ids, []);
  assert.deepEqual(run.after.ids, ["101", "103"]);
  assert.equal(run.after.metrics.coverage, 2 / 3);
  assert.deepEqual((await state()).body, initial);
  const ids = [randomUUID(), randomUUID()];
  const commit = (id, body) => send(domain + "/commands/" + id, body, "PUT");
  const payload = { ...command, proof: run.proof };
  assert.equal(
    (await commit(randomUUID(), { ...payload, proof: "bad" })).status,
    409,
  );
  const results = await Promise.all(ids.map((id) => commit(id, payload)));
  assert.deepEqual(results.map((r) => r.status).sort(), [200, 409]);
  const winner = results.find((r) => r.status === 200).body;
  assert.equal(winner.version, "1");
  assert.deepEqual((await commit(winner.commandId, payload)).body, winner);
  assert.equal(
    (await commit(winner.commandId, { ...payload, reason: "不同意图" })).status,
    409,
  );
  assert.deepEqual(
    (await send(domain + "/commands/" + winner.commandId + "?scene=home")).body,
    winner,
  );
  assert.equal((await state()).body.recent.length, 1);
  const rollback = {
    ...command,
    expectedVersion: "1",
    config: {},
    target: "0",
  };
  const back = (await preview(rollback)).body;
  assert.deepEqual(back.after.ids, []);
  assert.equal(
    (await commit(randomUUID(), { ...rollback, proof: back.proof })).body
      .version,
    "2",
  );
  assert.deepEqual((await state()).body.config, {});
  assert.equal((await send("experiment-series?file=ab-report-other.csv")).body.length, 0);
  assert.equal(
    (await send("experiment-series?file=ab-report-lab.csv")).body[0].mature,
    "4",
  );
  console.log(
    "同批复算、低频抑制、并发单胜、原号、冲突、新版本回滚与报表引用通过",
    winner.commandId,
  );
}
main().catch((e) => {
  console.error(e);
  process.exitCode = 1;
});
