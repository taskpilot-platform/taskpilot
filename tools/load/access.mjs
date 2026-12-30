// Who must not get messages, and what a client recovers after a reconnect, all while the room stays busy.
import { performance } from "node:perf_hooks";
import { setTimeout as sleep } from "node:timers/promises";
import { CHAT_LIMITS, ChatRoom, drive, until } from "./chat.mjs";
import { Ledger, checkGate } from "./ledger.mjs";
import { ChatConnection } from "./stomp.mjs";

const TRAFFIC_MS = 16_000;
const INTERVAL_MS = 2_000;
const OFFLINE_MS = 3_000;
const WAIT_MS = 10_000;
const NOT_CLOSED = { cause: "still open", code: null, at: NaN };

const endOf = (connection) => Promise.race([connection.ended, sleep(WAIT_MS, NOT_CLOSED, { ref: false })]);

async function outsider(room, user, runId) {
  const received = [];
  const listener = new ChatConnection({
    url: room.backend.url, token: user.token, projectId: room.projectId,
    onMessage: ({ content }) => received.push(room.ledger.receive({ receiver: user.id, content, at: performance.now() })),
  });
  await listener.connect();
  const { cause, code } = await endOf(listener);
  const sender = new ChatConnection({ url: room.backend.url, token: user.token, projectId: room.projectId, subscribe: false });
  await sender.connect();
  const content = `[${runId}-outsider] must not be stored`;
  sender.send(content);
  await sleep(1_000);
  sender.close();
  return { closedWith: cause, code, received: received.length, content };
}

async function reconnect(room, user) {
  const lastSeen = Math.max(...room.received.get(user.id));
  room.online.delete(user.id); // from now on it may miss messages
  room.connections.get(user.id).close();
  await sleep(OFFLINE_MS);
  const from = performance.now();
  await room.connect(user);
  const listening = await until(() => room.online.has(user.id), WAIT_MS);
  return { lastSeen, firstMessageAfterMs: listening ? Math.round(performance.now() - from) : "never" };
}

/** Runs `revoke` and reports when the connection of the user ends, relative to the answer of the server. */
async function revoked(room, user, revoke) {
  const connection = room.connections.get(user.id);
  room.online.delete(user.id); // until the server answers, both outcomes are fine
  await revoke();
  const answeredAt = performance.now();
  room.allowed.delete(user.id); // a message sent from now on must not arrive
  const { cause, code, at } = await endOf(connection);
  return { closedWith: cause, code, closedAfterAnswerMs: Math.round(at - answeredAt) };
}

export async function checkAccess({ backend, fixtureRoom, outsiderUser, runId, random }) {
  const ledger = new Ledger(runId);
  const room = new ChatRoom({ backend, ledger, ...fixtureRoom });
  const [manager, returning, removed, loggedOut] = fixtureRoom.members;
  const result = { runId, clients: fixtureRoom.members.length };
  try {
    await room.open();
    const traffic = drive({ rooms: [room], ledger, intervalMs: INTERVAL_MS, durationMs: TRAFFIC_MS, phase: "measure", random });
    await sleep(INTERVAL_MS);
    [result.outsider, result.reconnect, result.removedMember, result.logout] = await Promise.all([
      outsider(room, outsiderUser, runId),
      reconnect(room, returning),
      revoked(room, removed, () =>
        backend.call("DELETE", `/api/v1/projects/${fixtureRoom.projectId}/members/${removed.id}`, { user: manager })),
      revoked(room, loggedOut, () =>
        backend.call("POST", "/api/v1/auth/logout", { user: loggedOut, body: { refreshToken: loggedOut.refreshToken } })),
    ]);
    result.aborted = await traffic;
    await until(() => ledger.openDeliveries === 0, WAIT_MS);
  } finally {
    room.close();
  }
  const stored = await backend.history(manager, fixtureRoom.projectId);
  ledger.reconcile(stored);
  result.outsider.stored = stored.filter(({ content }) => content === result.outsider.content).length;
  // What the client got live plus what it asks for after a reconnect must be everything.
  const known = room.received.get(returning.id);
  const caughtUp = await backend.history(returning, fixtureRoom.projectId, result.reconnect.lastSeen);
  caughtUp.forEach(({ id }) => known.add(id));
  const first = Math.min(...known);
  result.reconnect.recovered = caughtUp.length;
  result.reconnect.missing = stored.filter(({ id }) => id >= first && !known.has(id)).length;
  result.summary = { ...ledger.summary("measure"), unexpectedDisconnects: room.unexpectedDisconnects.length };
  result.failures = [
    ...(result.aborted ? [`aborted: ${result.aborted}`] : []),
    ...checkGate(result.summary, CHAT_LIMITS),
    ...(result.outsider.received || result.outsider.stored || result.outsider.code === null ? ["outsider"] : []),
    ...(result.reconnect.missing !== 0 || result.reconnect.firstMessageAfterMs === "never" ? ["reconnect"] : []),
    ...(result.removedMember.code !== 4403 ? ["removed member stays connected"] : []),
    ...(result.logout.code !== 4401 ? ["logged out session stays connected"] : []),
  ];
  return result;
}
