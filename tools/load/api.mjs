// Response times of the requests that the project pages make most.
import { performance } from "node:perf_hooks";
import { setTimeout as sleep } from "node:timers/promises";
import { percentiles } from "./ledger.mjs";

// From docs/development/remediation/HF_PLAYBACK_LOAD_ACCEPTANCE.md.
export const API_LIMITS = { maxP95Ms: 800, maxIncrease: 1 };
const PAUSE_MS = 200;

function requests({ projectId }, tasks) {
  const project = `/api/v1/projects/${projectId}`;
  const task = (i) => tasks[i % tasks.length].id;
  return [
    ["my projects", "GET", () => "/api/v1/projects/my"],
    ["project", "GET", () => project],
    ["members", "GET", () => `${project}/members`],
    ["board", "GET", () => `${project}/board`],
    ["project tasks", "GET", () => `/api/v1/tasks?projectId=${projectId}`],
    ["task detail", "GET", (i) => `/api/v1/tasks/${task(i)}`],
    ["workload", "GET", () => `${project}/analytics/workload`],
    ["chat history", "GET", () => `${project}/chat/messages?size=50`],
    ["unread notifications", "GET", () => "/api/v1/notifications/my/unread-count"],
    ["add comment", "POST", (i) => `/api/v1/tasks/${task(i)}/comments`, (i) => ({ content: `Load comment ${i}` })],
  ];
}

/** Each user walks through all requests again and again with a short pause. The warm-up is not counted. */
export async function measureApi({ backend, room, tasks, users, warmupMs, measureMs, random }) {
  const mix = requests(room, tasks);
  const latencies = Object.fromEntries(mix.map(([name]) => [name, []]));
  const errors = [];
  const measureFrom = performance.now() + warmupMs;
  await Promise.all(users.map(async (user, offset) => {
    for (let i = offset; performance.now() < measureFrom + measureMs; i++) {
      const [name, method, path, body] = mix[i % mix.length];
      const startedAt = performance.now();
      try {
        await backend.call(method, path(i), { user, body: body?.(i) });
        if (startedAt >= measureFrom) latencies[name].push(performance.now() - startedAt);
      } catch (error) {
        errors.push(`${name}: ${error.message}`);
      }
      await sleep(PAUSE_MS * (0.5 + random()));
    }
  }));
  const all = Object.values(latencies).flat();
  return {
    users: users.length, measureMs, requests: all.length, errors: errors.length, errorExamples: errors.slice(0, 5), latencyMs: percentiles(all),
    byRequest: Object.fromEntries(Object.entries(latencies).map(([name, values]) => [name, { count: values.length, ...percentiles(values) }])),
  };
}

/** Returns the criteria that were not met by the baseline and by the same requests next to chat traffic. */
export function checkApi(baseline, withChat) {
  const failures = [];
  for (const [label, result] of [["baseline", baseline], ["with chat", withChat]]) {
    if (result.errors !== 0) failures.push(`${label}: errors=${result.errors}`);
    if (!(result.latencyMs.p95 <= API_LIMITS.maxP95Ms)) failures.push(`${label}: p95Ms=${result.latencyMs.p95}`);
  }
  const increase = withChat.latencyMs.p95 / baseline.latencyMs.p95 - 1;
  if (!(increase <= API_LIMITS.maxIncrease)) failures.push(`p95 increase=${Math.round(increase * 100)}%`);
  return failures;
}
