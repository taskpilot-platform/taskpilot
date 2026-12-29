# Chat load run

Measures the project chat over STOMP and the most used requests against an **isolated local** backend. It refuses every
target that is not a loopback address with a dedicated `taskpilot_uat_*` database. Needs Node 22+, Docker, and
`pg_stat_statements` preloaded in the database container.

```
node tools/load/run.mjs --environment <status.json> --out <folder> [--stages 10,50,100] [--measure 120] [--access]
node --test tools/load/
```

`status.json` holds `backendUrl`, `container`, `database` and `build`. `LOAD_METRICS_PASSWORD` is the Prometheus scrape
password of the backend; without it the backend CPU and connection pool are not sampled.

- Every client sends one message per `--interval` seconds at a random moment, whether or not the server keeps up.
- All clients of a stage are in one project unless the stage says otherwise (`100/10` is 100 clients in 10 projects).
- A stage passes when every message is stored once and delivered once to every member, nobody else gets it, no client is
  disconnected and p95 is at most 1000 ms. A backlog of more than 20 seconds of traffic stops the stage as failed.
- Harness and server share one machine: the numbers compare versions and find limits, they do not predict production.
