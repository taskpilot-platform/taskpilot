// Samples CPU, memory and the connection pool while a stage runs.
import { spawn } from "node:child_process";
import { cpus, freemem } from "node:os";
import { monitorEventLoopDelay } from "node:perf_hooks";

const SAMPLE_MS = 2_000;
const MB = 1024 * 1024;
const round = (value) => Math.round(value * 10) / 10;

/** Sum of one Prometheus metric over all label sets that contain `label`. */
export function metric(text, name, label = "") {
  let sum;
  for (const line of text.split("\n")) {
    if (line.startsWith(name) && "{ ".includes(line[name.length]) && line.includes(label)) {
      sum = (sum ?? 0) + Number(line.slice(line.lastIndexOf(" ") + 1));
    }
  }
  return sum;
}

function hostCpuTimes() {
  const times = cpus().map((cpu) => cpu.times);
  const total = times.reduce((sum, t) => sum + t.user + t.nice + t.sys + t.idle + t.irq, 0);
  return { total, idle: times.reduce((sum, t) => sum + t.idle, 0) };
}

/** `password` is the Prometheus scrape password of the backend; without it only host and database are sampled. */
export function startSampling({ backend, password }) {
  const series = {};
  const add = (name, value) => { if (Number.isFinite(value)) (series[name] ??= []).push(value); };
  const authorization = `Basic ${Buffer.from(`prometheus:${password}`).toString("base64")}`;
  const eventLoop = monitorEventLoopDelay({ resolution: 10 });
  eventLoop.enable();

  const docker = spawn("docker", ["stats", "--format", "{{.CPUPerc}} {{.MemUsage}}", backend.container]);
  docker.stdout.on("data", (chunk) => {
    for (const [, cpu, memory, unit] of String(chunk).matchAll(/([\d.]+)% ([\d.]+)(MiB|GiB)/g)) {
      add("databaseCpuPercentOfOneCore", Number(cpu));
      add("databaseMemoryMb", Number(memory) * (unit === "GiB" ? 1024 : 1));
    }
  });

  let before = hostCpuTimes();
  let failedScrapes = 0;
  const sample = async () => {
    const now = hostCpuTimes();
    add("hostCpuPercent", 100 * (1 - (now.idle - before.idle) / (now.total - before.total)));
    before = now;
    add("hostFreeMemoryMb", freemem() / MB);
    if (!password) return;
    try {
      const response = await fetch(`${backend.url}/actuator/prometheus`,
        { headers: { authorization }, signal: AbortSignal.timeout(SAMPLE_MS) });
      if (!response.ok) throw new Error(`status ${response.status}`);
      const text = await response.text();
      add("backendCpuPercent", 100 * metric(text, "process_cpu_usage"));
      add("backendHeapUsedMb", metric(text, "jvm_memory_used_bytes", 'area="heap"') / MB);
      add("backendLiveThreads", metric(text, "jvm_threads_live_threads"));
      add("poolActive", metric(text, "hikaricp_connections_active"));
      add("poolWaiting", metric(text, "hikaricp_connections_pending"));
      add("poolMax", metric(text, "hikaricp_connections_max"));
      add("chatSessions", metric(text, "taskpilot_websocket_sessions_active"));
    } catch {
      failedScrapes++;
    }
  };
  const timer = setInterval(sample, SAMPLE_MS);

  return function stop() {
    clearInterval(timer);
    docker.kill();
    eventLoop.disable();
    const result = Object.fromEntries(Object.entries(series).map(([name, values]) => [name, {
      mean: round(values.reduce((a, b) => a + b, 0) / values.length), max: round(Math.max(...values)), min: round(Math.min(...values)),
    }]));
    return { ...result, failedScrapes, harnessEventLoopDelayMs: { p99: round(eventLoop.percentile(99) / 1e6), max: round(eventLoop.max / 1e6) } };
  };
}

/** Counts the SQL statements of the application. pg_stat_statements must be preloaded in the container. */
export class SqlStatistics {
  constructor(backend) {
    this.backend = backend;
    backend.sql("CREATE EXTENSION IF NOT EXISTS pg_stat_statements;", "postgres"); // not in the application's database
  }

  reset() {
    this.backend.sql("SELECT pg_stat_statements_reset();", "postgres");
  }

  top(limit = 8) {
    const rows = this.backend.sql(
      `SELECT json_build_object('calls', calls, 'totalMs', round(total_exec_time::numeric), 'meanMs', round(mean_exec_time::numeric, 2),
         'sql', left(regexp_replace(query, '\\s+', ' ', 'g'), 50) || ' ... ' || right(regexp_replace(query, '\\s+', ' ', 'g'), 90))
       FROM pg_stat_statements s JOIN pg_database d ON d.oid = s.dbid
       WHERE d.datname = '${this.backend.database}' ORDER BY total_exec_time DESC LIMIT ${limit};`, "postgres");
    return rows ? rows.split("\n").map((row) => JSON.parse(row)) : [];
  }
}
