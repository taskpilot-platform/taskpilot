#!/usr/bin/env node
// Load run of the project chat and the most used requests against an isolated local backend. See README.md.
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { mkdirSync, readFileSync, readdirSync, writeFileSync } from "node:fs";
import { cpus, release, totalmem, type } from "node:os";
import { join } from "node:path";
import { parseArgs } from "node:util";
import { checkAccess } from "./access.mjs";
import { checkApi, measureApi } from "./api.mjs";
import { runChatStage, seededRandom } from "./chat.mjs";
import { Backend, createRoom, createTasks, createUsers } from "./fixture.mjs";
import { SqlStatistics } from "./resources.mjs";

const { values: options } = parseArgs({
  options: {
    environment: { type: "string" }, // JSON with backendUrl, container, database and build
    out: { type: "string" },
    stages: { type: "string", default: "10,50,100" }, // clients, or clients/rooms
    prime: { type: "string", default: "15" }, // seconds of discarded traffic that let the JVM compile the hot code
    warmup: { type: "string", default: "30" },
    measure: { type: "string", default: "120" },
    interval: { type: "string", default: "10" }, // seconds between two messages of the same client
    api: { type: "string", default: "25" }, // measured seconds, 0 to skip
    access: { type: "boolean", default: false },
    seed: { type: "string", default: "20261229" },
    note: { type: "string", default: "" },
  },
});
if (!options.environment || !options.out) {
  console.error("Usage: node run.mjs --environment <status.json> --out <folder> [--stages 10,50,100] [--access] ...");
  process.exit(2);
}

const API_USERS = 10;
const API_CHAT_CLIENTS = 50;
const API_WARMUP_MS = 5_000;
const ACCESS_CLIENTS = 10;
const TASKS = 40;

const ms = (seconds) => Number(seconds) * 1000;
const stages = options.stages.split(",").filter(Boolean).map((spec) => {
  const [clients, rooms = 1] = spec.split("/").map(Number);
  return { clients, rooms };
});
const environment = JSON.parse(readFileSync(options.environment, "utf8"));
const backend = new Backend(environment);
const metricsPassword = process.env.LOAD_METRICS_PASSWORD;
const random = seededRandom(Number(options.seed));
const tag = `r${Date.now().toString(36)}`;

function provenance() {
  const git = (...args) => execFileSync("git", args, { cwd: import.meta.dirname, encoding: "utf8" }).trim();
  const files = readdirSync(import.meta.dirname).filter((name) => name.endsWith(".mjs") && !name.endsWith(".test.mjs"));
  return {
    backend: environment.build,
    harness: {
      commit: git("rev-parse", "HEAD"), uncommitted: git("status", "--porcelain", "--", ".").split("\n").filter(Boolean),
      sha256: Object.fromEntries(files.map((name) =>
        [name, createHash("sha256").update(readFileSync(join(import.meta.dirname, name))).digest("hex")])),
    },
    target: { url: backend.url, container: backend.container, database: backend.database },
    machine: {
      cpu: cpus()[0].model.trim(), logicalCpus: cpus().length, memoryMb: Math.round(totalmem() / 1024 / 1024),
      os: `${type()} ${release()}`, node: process.version, postgres: backend.sql("SHOW server_version;"),
    },
  };
}

function table(run) {
  const lines = [
    "| Clients | Rooms | Sent | Stored | Expected | Received | Duplicate | Forbidden | p50 ms | p95 ms | p99 ms | Max ms | Disconnects | Backend CPU mean/max % | Pool active/waiting max | Result |",
    `|${" ---: |".repeat(15)} --- |`,
  ];
  for (const { clients, rooms, summary: s, resources: r = {}, failures } of run.stages) {
    const pair = (a, b) => `${a ?? "-"}/${b ?? "-"}`;
    lines.push(`| ${[clients, rooms, s.sent, s.persisted, s.expectedDeliveries, s.uniqueDeliveries, s.duplicates, s.forbiddenDeliveries,
      s.latencyMs.p50, s.latencyMs.p95, s.latencyMs.p99, s.latencyMs.max, s.unexpectedDisconnects,
      pair(r.backendCpuPercent?.mean, r.backendCpuPercent?.max), pair(r.poolActive?.max, r.poolWaiting?.max),
      failures.length ? `FAIL: ${failures.join("; ")}` : "PASS"].join(" | ")} |`);
  }
  return lines.join("\n");
}

const run = { tag, note: options.note, startedAt: new Date().toISOString(), options: { ...options }, provenance: provenance(), stages: [] };
mkdirSync(options.out, { recursive: true });
const save = () => writeFileSync(join(options.out, `${tag}.json`), JSON.stringify(run, null, 1));

try {
  const clients = Math.max(...stages.map((stage) => stage.clients), ms(options.api) ? API_CHAT_CLIENTS : 0, ACCESS_CLIENTS);
  const [outsiderUser, ...users] = await createUsers(backend, tag, clients + 1);
  const statistics = new SqlStatistics(backend);
  const fixtures = new Map(); // "clients/rooms" -> rooms
  const roomsFor = async (count, rooms) => {
    const key = `${count}/${rooms}`;
    if (!fixtures.has(key)) {
      fixtures.set(key, await Promise.all(Array.from({ length: rooms }, (_, room) =>
        createRoom(backend, `Load ${tag} ${key} ${room}`, users.slice(0, count).filter((_, i) => i % rooms === room)))));
    }
    return fixtures.get(key);
  };
  const chat = async (stage, name, extra = {}) => runChatStage({
    backend, fixtureRooms: await roomsFor(stage.clients, stage.rooms), runId: `${tag}-${name}`, warmupMs: ms(options.warmup),
    measureMs: ms(options.measure), intervalMs: ms(options.interval), random, metricsPassword, statistics, ...extra,
  });

  if (ms(options.prime)) {
    const primed = await chat({ clients: Math.min(clients, 50), rooms: 1 }, "prime", { warmupMs: 0, measureMs: ms(options.prime), intervalMs: 5_000 });
    run.prime = { discarded: true, summary: primed.summary, aborted: primed.aborted };
  }
  for (const stage of stages) {
    const result = await chat(stage, `${stage.clients}x${stage.rooms}`);
    run.stages.push(result);
    save();
    console.log(`${stage.clients} clients / ${stage.rooms} rooms: ${result.failures.join("; ") || "PASS"} ${JSON.stringify(result.summary.latencyMs)}`);
  }
  if (ms(options.api)) {
    const [room] = await roomsFor(API_CHAT_CLIENTS, 1);
    const api = {
      backend, room, tasks: await createTasks(backend, room, TASKS), users: room.members.slice(0, API_USERS),
      warmupMs: API_WARMUP_MS, measureMs: ms(options.api), random,
    };
    const baseline = await measureApi(api);
    const stage = await chat({ clients: API_CHAT_CLIENTS, rooms: 1 }, "api",
      { warmupMs: 0, measureMs: API_WARMUP_MS + ms(options.api), during: () => measureApi(api) });
    const { during: withChat, ...chatStage } = stage;
    run.api = { baseline, withChat, chatStage, failures: [...checkApi(baseline, withChat), ...stage.failures.map((failure) => `chat: ${failure}`)] };
    console.log(`API: ${run.api.failures.join("; ") || "PASS"} baseline p95=${baseline.latencyMs.p95} with chat p95=${withChat.latencyMs.p95}`);
  }
  if (options.access) {
    const fixtureRoom = await createRoom(backend, `Load ${tag} access`, users.slice(0, ACCESS_CLIENTS));
    run.access = await checkAccess({ backend, fixtureRoom, outsiderUser, runId: `${tag}-access`, random });
    console.log(`Access: ${run.access.failures.join("; ") || "PASS"}`);
  }
  run.result = [...run.stages, run.api, run.access].some((part) => part?.failures.length) ? "FAIL" : "PASS";
} catch (error) {
  run.result = "ERROR";
  run.error = String(error.stack ?? error);
  console.error(run.error);
} finally {
  run.finishedAt = new Date().toISOString();
  save();
}
const report = `# Load run ${tag}: ${run.result}\n\n${options.note}\n\n${table(run)}\n`;
writeFileSync(join(options.out, `${tag}.md`), report);
console.log(`\n${report}`);
process.exit(run.result === "PASS" ? 0 : 1);
