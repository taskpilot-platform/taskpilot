// Bookkeeping for a chat load run: who should have received which message, who did, and what was stored.

export const NOT_MEASURED = "NOT_MEASURED";

const NOBODY = new Set();
const ratio = (part, whole) => (whole > 0 ? part / whole : NOT_MEASURED);

/** Nearest-rank percentiles of an unsorted list of milliseconds. */
export function percentiles(values) {
  if (values.length === 0) {
    return { p50: NOT_MEASURED, p95: NOT_MEASURED, p99: NOT_MEASURED, max: NOT_MEASURED, mean: NOT_MEASURED };
  }
  const sorted = Float64Array.from(values).sort();
  const round = (value) => Math.round(value * 10) / 10;
  const at = (p) => round(sorted[Math.max(0, Math.ceil(sorted.length * p) - 1)]);
  return { p50: at(0.5), p95: at(0.95), p99: at(0.99), max: at(1), mean: round(sorted.reduce((a, b) => a + b, 0) / sorted.length) };
}

export class Ledger {
  #messages = new Map(); // marker -> { at, phase, eligible, optional, latencyByReceiver, duplicates, forbidden, storedIds }
  #sequence = 0;
  #reconciled = false;
  /** Deliveries that are still expected. It keeps growing when the server falls behind. */
  openDeliveries = 0;

  constructor(runId) {
    this.runId = runId;
    this.markerPattern = /^\[([\w-]+:\d+)\]/;
  }

  /**
   * Registers a message and returns its text. `eligible` holds the receivers that are online and allowed now, so
   * each of them must get it. `optional` holds those who may get it or not, for example while they reconnect.
   */
  send({ sender, at, phase, eligible, optional = NOBODY, padding = 0 }) {
    const marker = `${this.runId}-${sender}:${++this.#sequence}`;
    this.#messages.set(marker, {
      at, phase, eligible, optional, latencyByReceiver: new Map(), duplicates: 0, forbidden: 0, storedIds: new Set(),
    });
    this.openDeliveries += eligible.size;
    return `[${marker}] ${"x".repeat(padding)}`.trimEnd();
  }

  #find(content) {
    return this.#messages.get(this.markerPattern.exec(content)?.[1]);
  }

  receive({ receiver, content, at }) {
    const message = this.#find(content);
    if (!message) return "other";
    if (!message.eligible.has(receiver)) {
      if (message.optional.has(receiver)) return "optional";
      message.forbidden++;
      return "forbidden";
    }
    if (message.latencyByReceiver.has(receiver)) {
      message.duplicates++;
      return "duplicate";
    }
    message.latencyByReceiver.set(receiver, at - message.at);
    this.openDeliveries--;
    return "first";
  }

  /** Marks messages found in the history API. Rows of other runs are ignored. */
  reconcile(history) {
    this.#reconciled = true;
    for (const { id, content } of history) this.#find(content)?.storedIds.add(id);
  }

  summary(phase) {
    const messages = [...this.#messages.values()].filter((m) => m.phase === phase);
    const total = (pick) => messages.reduce((sum, m) => sum + pick(m), 0);
    const stored = (m) => m.storedIds.size > 0;
    const sent = messages.length;
    const persisted = total((m) => +stored(m));
    const expectedDeliveries = total((m) => m.eligible.size);
    const uniqueDeliveries = total((m) => m.latencyByReceiver.size);
    const fromHistory = (value) => (this.#reconciled ? value : NOT_MEASURED);
    return {
      sent,
      persisted: fromHistory(persisted),
      storedTwice: fromHistory(total((m) => +(m.storedIds.size > 1))),
      lostPersisted: fromHistory(sent - persisted),
      persistedNotDelivered: fromHistory(total((m) => +(stored(m) && m.latencyByReceiver.size === 0))),
      expectedDeliveries,
      uniqueDeliveries,
      missingDeliveries: expectedDeliveries - uniqueDeliveries,
      deliveryRatio: ratio(uniqueDeliveries, expectedDeliveries),
      duplicates: total((m) => m.duplicates),
      forbiddenDeliveries: total((m) => m.forbidden),
      latencyMs: percentiles(messages.flatMap((m) => [...m.latencyByReceiver.values()])),
    };
  }
}

/** Returns the criteria that were not met. A value that was not measured never passes. */
export function checkGate(summary, { minDeliveryRatio, maxP95Ms }) {
  const failures = [];
  const require = (name, value, passed) => {
    if (typeof value !== "number" || !passed(value)) failures.push(`${name}=${value}`);
  };
  require("deliveryRatio", summary.deliveryRatio, (v) => v >= minDeliveryRatio);
  for (const name of ["lostPersisted", "storedTwice", "duplicates", "forbiddenDeliveries", "unexpectedDisconnects"]) {
    require(name, summary[name], (v) => v === 0);
  }
  require("p95Ms", summary.latencyMs.p95, (v) => v <= maxP95Ms);
  return failures;
}
