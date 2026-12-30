// One chat stage: connect the clients, warm up, measure, wait for the rest and compare with the stored history.
import { performance } from "node:perf_hooks";
import { setTimeout as sleep } from "node:timers/promises";
import { inParallel } from "./fixture.mjs";
import { Ledger, checkGate, percentiles } from "./ledger.mjs";
import { startSampling } from "./resources.mjs";
import { ChatConnection } from "./stomp.mjs";

// From docs/development/remediation/HF_PLAYBACK_LOAD_ACCEPTANCE.md; nothing may get lost or reach the wrong person.
export const CHAT_LIMITS = { minDeliveryRatio: 1, maxP95Ms: 1000 };
const RUNAWAY_SECONDS = 20;
const DRAIN_MS = 30_000;
const PADDING = 80;

export async function until(condition, timeoutMs) {
  const deadline = performance.now() + timeoutMs;
  while (!condition()) {
    if (performance.now() > deadline) return false;
    await sleep(20);
  }
  return true;
}

/** A repeatable random generator (mulberry32), so that two runs send at the same moments. */
export function seededRandom(seed) {
  return () => {
    seed = (seed + 0x6d2b79f5) | 0;
    let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

/** The members of one project and their connections. */
export class ChatRoom {
  allowed; // may get messages
  online = new Set(); // are known to get messages
  connections = new Map();
  received = new Map(); // user id -> ids of the messages this user got
  unexpectedDisconnects = [];
  #closing = false;

  constructor({ backend, ledger, projectId, members }) {
    Object.assign(this, { backend, ledger, projectId, members });
    this.allowed = new Set(members.map((user) => user.id));
  }

  async connect(user) {
    const connection = new ChatConnection({
      url: this.backend.url, token: user.token, projectId: this.projectId,
      onMessage: ({ id, content }) => {
        this.ledger.receive({ receiver: user.id, content, at: performance.now() });
        if (!this.received.has(user.id)) this.received.set(user.id, new Set());
        this.received.get(user.id).add(id);
        if (this.allowed.has(user.id)) this.online.add(user.id);
      },
    });
    connection.ended.then(({ cause, code }) => {
      const expected = this.#closing || !this.online.has(user.id);
      this.online.delete(user.id);
      if (!expected) this.unexpectedDisconnects.push({ userId: user.id, cause, code });
    });
    await connection.connect();
    this.connections.set(user.id, connection);
    return connection;
  }

  async open() {
    await inParallel(this.members, 20, (user) => this.connect(user));
    // The server does not confirm a subscription, so send messages until everybody has got one.
    for (let attempt = 0; this.online.size < this.members.length; attempt++) {
      if (attempt === 10) throw new Error(`Only ${this.online.size} of ${this.members.length} clients get messages`);
      this.send(this.members[0], "setup");
      await until(() => this.online.size === this.members.length, 3_000);
    }
  }

  /** Returns false when the user has no open connection. */
  send(user, phase) {
    const connection = this.connections.get(user.id);
    if (!connection?.open) return false;
    connection.send(this.ledger.send({
      sender: user.id, at: performance.now(), phase, eligible: new Set(this.online), optional: new Set(this.allowed), padding: PADDING,
    }));
    return true;
  }

  close() {
    this.#closing = true;
    this.connections.forEach((connection) => connection.close());
  }
}

/**
 * Every client sends once per interval at a random moment. The schedule does not wait for the server: a slow server
 * gets a backlog, not less load. Returns why it stopped early, if it did.
 */
export async function drive({ rooms, ledger, intervalMs, durationMs, phase, random, lateness = [] }) {
  const senders = rooms.flatMap((room) => room.members.map((user) => ({ room, user })));
  const deliveriesPerSecond = rooms.reduce((sum, room) => sum + room.members.length ** 2, 0) / (intervalMs / 1000);
  const start = performance.now();
  for (let from = 0; from < durationMs; from += intervalMs) {
    const slot = senders.map((sender) => ({ ...sender, due: start + from + random() * intervalMs })).sort((a, b) => a.due - b.due);
    for (const { room, user, due } of slot) {
      const wait = due - performance.now();
      if (wait > 0) await sleep(wait);
      if (ledger.openDeliveries > RUNAWAY_SECONDS * deliveriesPerSecond) {
        return `backlog of ${ledger.openDeliveries} deliveries, more than ${RUNAWAY_SECONDS} seconds of traffic`;
      }
      lateness.push(performance.now() - due);
      room.send(user, phase);
    }
  }
  await sleep(Math.max(0, start + durationMs - performance.now()));
  return null;
}

/** `during` runs next to the measured traffic, for example API requests. */
export async function runChatStage({ backend, fixtureRooms, runId, warmupMs, measureMs, intervalMs, random, metricsPassword, statistics, during }) {
  const ledger = new Ledger(runId);
  const rooms = fixtureRooms.map((room) => new ChatRoom({ backend, ledger, ...room }));
  const clients = rooms.reduce((sum, room) => sum + room.members.length, 0);
  const stage = { runId, clients, rooms: rooms.length, intervalMs, warmupMs, measureMs, startedAt: new Date().toISOString() };
  const lateness = [];
  try {
    await Promise.all(rooms.map((room) => room.open()));
    stage.aborted = await drive({ rooms, ledger, intervalMs, durationMs: warmupMs, phase: "warmup", random });
    if (!stage.aborted) {
      statistics.reset();
      const stopSampling = startSampling({ backend, password: metricsPassword });
      const traffic = drive({ rooms, ledger, intervalMs, durationMs: measureMs, phase: "measure", random, lateness });
      stage.during = await during?.();
      stage.aborted = await traffic;
      stage.resources = stopSampling();
      stage.topSql = statistics.top();
    }
    const drainFrom = performance.now();
    stage.drained = await until(() => ledger.openDeliveries === 0, DRAIN_MS);
    stage.drainMs = Math.round(performance.now() - drainFrom);
  } finally {
    rooms.forEach((room) => room.close());
  }
  for (const [i, room] of rooms.entries()) {
    const stored = await backend.history(room.members[0], room.projectId, fixtureRooms[i].lastMessageId);
    fixtureRooms[i].lastMessageId = stored.at(-1)?.id ?? fixtureRooms[i].lastMessageId;
    ledger.reconcile(stored);
  }
  const disconnects = rooms.flatMap((room) => room.unexpectedDisconnects);
  stage.disconnects = disconnects.slice(0, 20);
  stage.sendLatenessMs = percentiles(lateness);
  stage.summary = { ...ledger.summary("measure"), unexpectedDisconnects: disconnects.length };
  stage.failures = [...(stage.aborted ? [`aborted: ${stage.aborted}`] : []), ...checkGate(stage.summary, CHAT_LIMITS)];
  return stage;
}
