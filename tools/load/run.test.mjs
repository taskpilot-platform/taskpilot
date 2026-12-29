import assert from "node:assert/strict";
import test from "node:test";
import { checkApi } from "./api.mjs";
import { drive, seededRandom } from "./chat.mjs";
import { Backend, inParallel } from "./fixture.mjs";
import { metric } from "./resources.mjs";

test("only a dedicated database on a loopback backend is accepted", () => {
  const target = { backendUrl: "http://127.0.0.1:18094", container: "c", database: "taskpilot_uat_load" };
  assert.equal(new Backend(target).url, "http://127.0.0.1:18094");
  for (const database of ["taskpilot", "postgres", "taskpilot_uat_x; DROP", undefined]) {
    assert.throws(() => new Backend({ ...target, database }), /taskpilot_uat_/, String(database));
  }
  assert.throws(() => new Backend({ ...target, backendUrl: "https://example.com" }), /loopback/);
});

test("a metric is summed over its label sets and not mixed up with longer names", () => {
  const text = [
    '# HELP jvm_memory_used_bytes text', 'jvm_memory_used_bytes{area="heap",id="a"} 10', 'jvm_memory_used_bytes{area="heap",id="b"} 5.5E1',
    'jvm_memory_used_bytes{area="nonheap",id="c"} 1000', "process_cpu_usage 0.25", "process_cpu_usage_total 9",
  ].join("\n");
  assert.equal(metric(text, "jvm_memory_used_bytes", 'area="heap"'), 65);
  assert.equal(metric(text, "process_cpu_usage"), 0.25);
  assert.equal(metric(text, "missing"), undefined);
});

test("parallel work handles every item once", async () => {
  const seen = [];
  await inParallel([1, 2, 3, 4, 5], 2, async (item, index) => { seen.push([index, item]); });
  assert.deepEqual(seen.sort(), [[0, 1], [1, 2], [2, 3], [3, 4], [4, 5]]);
});

function fakeRoom(size, onSend = () => {}) {
  const sent = [];
  return { sent, members: Array.from({ length: size }, (_, id) => ({ id })), send: (user, phase) => { sent.push([user.id, phase]); onSend(); } };
}

test("every client sends once per interval, in an order that the seed repeats", async () => {
  const run = async () => {
    const room = fakeRoom(5);
    const stopped = await drive({
      rooms: [room], ledger: { openDeliveries: 0 }, intervalMs: 20, durationMs: 60, phase: "measure", random: seededRandom(7),
    });
    assert.equal(stopped, null);
    return room.sent;
  };
  const first = await run();
  assert.equal(first.length, 15);
  for (let id = 0; id < 5; id++) assert.equal(first.filter(([user]) => user === id).length, 3);
  assert.deepEqual(await run(), first);
});

test("the traffic stops when the backlog runs away", async () => {
  const ledger = { openDeliveries: 0 };
  const room = fakeRoom(10, () => { ledger.openDeliveries += 1_000; }); // nothing is ever delivered
  const stopped = await drive({ rooms: [room], ledger, intervalMs: 100, durationMs: 100, phase: "measure", random: seededRandom(7) });
  // 10 clients x 10 receivers per 100 ms are 1000 deliveries per second, so 20 seconds of traffic are 20000.
  assert.equal(stopped, null);
  ledger.openDeliveries = 20_001;
  assert.match(await drive({ rooms: [room], ledger, intervalMs: 100, durationMs: 100, phase: "measure", random: seededRandom(7) }), /backlog of 20001/);
});

test("the API gate needs a measured p95, no errors and at most a doubled p95 next to chat traffic", () => {
  const result = (p95, errors = 0) => ({ errors, latencyMs: { p95 } });
  assert.deepEqual(checkApi(result(100), result(200)), []);
  assert.deepEqual(checkApi(result(100), result(201)), ["p95 increase=101%"]);
  assert.deepEqual(checkApi(result(500), result(801)), ["with chat: p95Ms=801"]);
  assert.deepEqual(checkApi(result(100, 1), result(100)), ["baseline: errors=1"]);
  assert.equal(checkApi(result("NOT_MEASURED"), result("NOT_MEASURED")).length, 3);
});
