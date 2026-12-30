import assert from "node:assert/strict";
import test from "node:test";
import { Ledger, NOT_MEASURED, checkGate } from "./ledger.mjs";

const everyone = new Set([1, 2, 3]);

function ledgerWithOneMessage(overrides = {}) {
  const ledger = new Ledger("run1");
  const content = ledger.send({ sender: 1, at: 100, phase: "measure", eligible: everyone, ...overrides });
  return { ledger, content };
}

test("each eligible receiver counts once and latency is receive time minus send time", () => {
  const { ledger, content } = ledgerWithOneMessage();
  [[1, 110], [2, 120], [3, 130]].forEach(([receiver, at]) => ledger.receive({ receiver, content, at }));
  ledger.reconcile([{ id: 7, content }]);
  const summary = ledger.summary("measure");
  assert.equal(summary.expectedDeliveries, 3);
  assert.equal(summary.uniqueDeliveries, 3);
  assert.equal(summary.deliveryRatio, 1);
  assert.deepEqual(summary.latencyMs, { p50: 20, p95: 30, p99: 30, max: 30, mean: 20 });
});

test("a duplicate is reported and does not hide a receiver that got nothing", () => {
  const { ledger, content } = ledgerWithOneMessage();
  [1, 2, 2].forEach((receiver) => ledger.receive({ receiver, content, at: 110 }));
  const summary = ledger.summary("measure");
  assert.equal(summary.uniqueDeliveries, 2);
  assert.equal(summary.duplicates, 1);
  assert.equal(summary.missingDeliveries, 1);
});

test("late and out-of-order deliveries keep the latency of their own message", () => {
  const ledger = new Ledger("run1");
  const only = new Set([2]);
  const first = ledger.send({ sender: 1, at: 0, phase: "measure", eligible: only });
  const second = ledger.send({ sender: 1, at: 1000, phase: "measure", eligible: only });
  ledger.receive({ receiver: 2, content: second, at: 1010 });
  ledger.receive({ receiver: 2, content: first, at: 9000 });
  const summary = ledger.summary("measure");
  assert.equal(summary.latencyMs.max, 9000);
  assert.equal(summary.uniqueDeliveries, 2);
});

test("a delivery to someone without access is forbidden and not a success", () => {
  const { ledger, content } = ledgerWithOneMessage({ eligible: new Set([1, 2]) });
  ledger.receive({ receiver: 3, content, at: 110 });
  const summary = ledger.summary("measure");
  assert.equal(summary.forbiddenDeliveries, 1);
  assert.equal(summary.uniqueDeliveries, 0);
});

test("warm-up messages stay out of the measured numbers", () => {
  const ledger = new Ledger("run1");
  const warm = ledger.send({ sender: 1, at: 0, phase: "warmup", eligible: everyone });
  ledger.receive({ receiver: 1, content: warm, at: 5000 });
  const measured = ledger.send({ sender: 1, at: 6000, phase: "measure", eligible: new Set([1]) });
  ledger.receive({ receiver: 1, content: measured, at: 6010 });
  const summary = ledger.summary("measure");
  assert.equal(summary.sent, 1);
  assert.equal(summary.latencyMs.max, 10);
});

test("history separates stored, undelivered and lost messages", () => {
  const ledger = new Ledger("run1");
  const send = () => ledger.send({ sender: 1, at: 0, phase: "measure", eligible: new Set([2]) });
  const [delivered, undelivered, lost] = [send(), send(), send()];
  ledger.receive({ receiver: 2, content: delivered, at: 5 });
  ledger.reconcile([{ id: 1, content: delivered }, { id: 2, content: undelivered }]);
  const summary = ledger.summary("measure");
  assert.equal(summary.persisted, 2);
  assert.equal(summary.persistedNotDelivered, 1);
  assert.equal(summary.lostPersisted, 1, lost);
});

test("someone who reconnects may get a message or miss it, and neither counts", () => {
  const { ledger, content } = ledgerWithOneMessage({ eligible: new Set([1]), optional: new Set([2]) });
  assert.equal(ledger.receive({ receiver: 1, content, at: 110 }), "first");
  assert.equal(ledger.receive({ receiver: 2, content, at: 110 }), "optional");
  const summary = ledger.summary("measure");
  assert.equal(summary.expectedDeliveries, 1);
  assert.equal(summary.uniqueDeliveries, 1);
  assert.equal(summary.forbiddenDeliveries, 0);
  assert.equal(ledger.openDeliveries, 0);
});

test("a message stored twice is visible even though both rows have the same content", () => {
  const { ledger, content } = ledgerWithOneMessage();
  ledger.reconcile([{ id: 1, content }, { id: 2, content }]);
  assert.equal(ledger.summary("measure").storedTwice, 1);
});

test("without reconciliation persistence is not measured instead of zero", () => {
  const { ledger } = ledgerWithOneMessage();
  assert.equal(ledger.summary("measure").persisted, NOT_MEASURED);
  assert.equal(ledger.summary("measure").lostPersisted, NOT_MEASURED);
});

test("messages of other runs are ignored", () => {
  const { ledger } = ledgerWithOneMessage();
  assert.equal(ledger.receive({ receiver: 1, content: new Ledger("run2").send({ sender: 1, at: 0, phase: "measure", eligible: everyone }), at: 1 }), "other");
  assert.equal(ledger.receive({ receiver: 1, content: "hello", at: 1 }), "other");
  assert.equal(ledger.summary("measure").uniqueDeliveries, 0);
});

test("open deliveries show a growing backlog", () => {
  const { ledger, content } = ledgerWithOneMessage();
  assert.equal(ledger.openDeliveries, 3);
  [1, 1].forEach((receiver) => ledger.receive({ receiver, content, at: 110 })); // the duplicate changes nothing
  assert.equal(ledger.openDeliveries, 2);
  ledger.send({ sender: 1, at: 200, phase: "measure", eligible: everyone });
  assert.equal(ledger.openDeliveries, 5);
});

const good = {
  deliveryRatio: 1, lostPersisted: 0, storedTwice: 0, duplicates: 0, forbiddenDeliveries: 0, unexpectedDisconnects: 0,
  latencyMs: { p95: 1000 },
};
const limits = { minDeliveryRatio: 1, maxP95Ms: 1000 };

test("the gate passes only when every criterion was measured and met", () => {
  assert.deepEqual(checkGate(good, limits), []);
  assert.deepEqual(checkGate({ ...good, deliveryRatio: 0.999 }, limits), ["deliveryRatio=0.999"]);
  assert.deepEqual(checkGate({ ...good, latencyMs: { p95: 1000.1 } }, limits), ["p95Ms=1000.1"]);
  for (const name of ["lostPersisted", "storedTwice", "duplicates", "forbiddenDeliveries", "unexpectedDisconnects"]) {
    assert.deepEqual(checkGate({ ...good, [name]: 1 }, limits), [`${name}=1`]);
    assert.deepEqual(checkGate({ ...good, [name]: NOT_MEASURED }, limits), [`${name}=${NOT_MEASURED}`]);
  }
});

test("an empty stage is not measured and cannot pass", () => {
  const summary = new Ledger("run1").summary("measure");
  assert.equal(summary.deliveryRatio, NOT_MEASURED);
  assert.equal(summary.latencyMs.p95, NOT_MEASURED);
  assert.ok(checkGate(summary, limits).length >= 3);
});
