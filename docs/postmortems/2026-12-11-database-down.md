# Postmortem: database down — balance reads hung ~30 s then failed for 4–7 minutes

| Field | Value |
|---|---|
| Date | 2026-12-11 (original drill) · validated by a controlled re-run 2026-12-14 |
| Duration | 11 Dec: DB down 11:49:27 → 11:53:15 (3 m 48 s), app serving again 11:53:51; misleading 000s until 13:40 (dead port-forward). 14 Dec re-run: 09:38:40 → 09:45:18 (6 m 38 s) |
| Severity | SEV-2 (lab drill) — a payment API that hangs every read is an outage even with no data loss |
| Detected by | Alert (`PostgresDown`, critical, fired 70 s after scale-down in the re-run); on 11 Dec likely the human — alert history was lost (see "What went poorly") |
| Author | obs lane |
| Drill | Drill 1: database down |

## Summary

Scaling the PostgreSQL deployment to 0 shuts the database down cleanly, but the
app keeps accepting traffic: its readiness probe checks Spring's readiness
state, not the database, so the pod stays Ready and the ingress keeps routing.
Every request then blocks ~30 s in HikariCP waiting for a connection and fails
with a 500 — a slow failure, not a fast one. The `PostgresDown` alert (based on
kube-state-metrics, independent of the app) fired 70 s after the shutdown and
reached Telegram. On restore the **same app pod self-healed in under a second**
(200 in 3 ms, zero restarts) — Hikari reconnected as soon as the database
accepted connections. No data was lost: postgres performed a clean shutdown
with a final checkpoint, and its data lives on a PVC.

## Timeline — original drill, 11 Dec (reconstructed from Loki + the traffic log)

| Time | Event |
|---|---|
| 11:49:27 | `scale deploy/payment-api-postgres --replicas=0` — postgres logs `received fast shutdown request`, checkpoint complete, `database system is shut down` |
| 11:49:27 | last HTTP 200 in the traffic log |
| 11:49:29 | first Hikari WARN (`Failed to validate connection`); observation port-forward dies here and is never restarted — every later `000` is an artifact, not service state |
| 11:49:59 | first ERROR 30 s later: `Connection to payment-api-postgres:5432 refused` → `Connection is not available, request timed out` → servlet exceptions (the Hikari `connectionTimeout` in action) |
| 11:49:29 → 11:53:21 | 1272 log lines: 123 SQL exceptions, 41 `CannotCreateTransactionException`, 41 `ConnectException` |
| 11:53:15 | postgres scaled back up — new pod `-45pkj` starts |
| 11:53:31 | app redeployed (new pod `-p55g5` from a new ReplicaSet) rather than waiting for self-heal |
| 11:53:51 | old pod's **graceful** shutdown (SIGTERM → Tomcat graceful shutdown → Hikari shutdown) — a rollout, not a kill |
| 13:40:37 | traffic loop ends, still logging 000s — the dead port-forward was never noticed |

## Timeline — controlled re-run, 14 Dec (live evidence)

| Time | Event |
|---|---|
| 09:38:40 | postgres scaled to 0; traffic switched to the **ingress** so real HTTP codes are visible |
| 09:38:40 | requests immediately start hanging (curl `-m 3` → 000; untimed request still unanswered after 40 s) while the app pod stays `ready=true` |
| 09:39:50 | `PostgresDown` (critical) fires — 70 s after scale-down (`for: 1m`) → Telegram |
| 09:41:50 | `PaymentApiHighLatencyP95` and `PaymentApiHighErrorRate` (warning) fire — the hung requests finally *complete* with 500s after ~30 s each, which is the first moment the HTTP metrics can see them |
| 09:44:47 | postgres scaled back up |
| 09:45:18 | postgres Ready; 09:45:19 first request → **200 in 3 ms, same pod, 0 restarts** |
| 09:45:50 | `PostgresDown` resolves → Telegram resolve message |
| 09:46:14 | `AlertmanagerClusterCrashlooping` fires again — the clock-drift false positive from the OOM drill, confirming it is chronic while the VM clock drifts |

Traffic during the re-run: **88 × 000 while down, 49 × 200 after restore**
(2 transitional 000s at the boundary).

## Impact

- **11 Dec:** every balance read and transfer hung ~30 s then failed with 500
  for 3 m 48 s; the observation gap (dead port-forward) then hid the true
  state for 111 minutes, which is why the task board said "paused mid-drill" —
  the system had actually recovered at 11:53.
- **14 Dec re-run:** 88 requests hung and produced no response within the
  client timeout; zero completed requests succeeded during the down window.
- No data loss: postgres shut down cleanly (final checkpoint) and its PVC
  survives pod replacement.

## Root cause

The drill scaled the database to 0. The damage pattern is set by two
configuration decisions:

1. **Readiness does not include the database.** The probe hits
   `/actuator/health/readiness`, which reports Spring's `readinessState`
   (startup/shutdown only). With the DB gone the pod stays Ready, so endpoints
   keep the pod, the ingress keeps routing, and users get a 30-second hang
   instead of an immediate 502. Evidence: pod `ready=true` throughout the down
   window while requests never completed.
2. **HikariCP's default `connectionTimeout` is 30 s.** Each request blocks in
   `getConnection()` for 30 s before throwing
   `Connection is not available, request timed out` — visible as the exact
   11:49:29 → 11:49:59 gap on 11 Dec.

The alerting path worked because `PostgresDown` reads
`kube_pod_status_ready` for the postgres pod — infrastructure truth that does
not depend on the broken application.

## What went well

- `PostgresDown` fired 70 s after the shutdown and was delivered to Telegram
  (fire and resolve both confirmed in `alertmanager_notifications_total`).
- Recovery needed no intervention beyond scaling up: the same pod self-healed
  in <1 s (200 in 3 ms) — Hikari's pool reconnects on demand.
- Clean shutdown + PVC = no data loss; the database came back with its
  checkpoint intact.
- Loki's PVC preserved the entire 11 Dec incident, allowing a faithful
  reconstruction two days later even after the cluster was stopped and
  restarted.
- The re-run used ingress-based traffic instead of a port-forward, so real
  HTTP behaviour (hangs) was observable rather than a dead socket's 000s.

## What went poorly

- **The alert and error history from 11 Dec is gone.** Prometheus has no PVC
  (`storage-loki-0` is the only claim in `monitoring`) — its TSDB is wiped on
  every cluster restart, and Alertmanager keeps no history either. The
  postmortem had to be rebuilt from Loki and a traffic log; the only reason it
  could be is that Loki was given persistence and the others were not.
- **The original drill's observation channel failed silently.** The
  port-forward died 2 s after the drill began and nobody noticed for 111
  minutes — 186 consecutive `000`s read as "the service is down" when the
  service had actually recovered 100 minutes earlier. A drill should assert
  its own observability (the re-run's ingress loop does).
- **The app fails slowly.** Without a DB check in readiness, a payment API
  hangs its callers for 30 s per request — worse for clients and for thread
  exhaustion than a fast 502.
- **`PaymentApiHighErrorRate` is blind while requests hang.** HTTP metrics
  only record *completed* requests; the error-rate and p95 alerts could not
  fire until the backlog drained after recovery — they fired at 09:41:50,
  minutes after the outage began, and only because requests eventually
  completed.
- `AlertmanagerClusterCrashlooping` fired again (09:46:14) — the chronic
  clock-drift false positive documented in the OOM drill.

## Action items

- [ ] (obs) Give Prometheus persistence (`prometheus.prometheusSpec.storageSpec`)
      so alert history survives restarts — a postmortem that depends on Loki
      alone is luck, not design
- [ ] (app) Include the datasource in the readiness group
      (`management.endpoint.health.group.readiness.include`) so a DB outage
      removes the pod from endpoints and clients get an immediate 502 instead
      of a 30 s hang
- [ ] (app) Alert on hangs, not just completions — e.g. a slow-request counter
      or `max(http_server_requests_seconds)`, since the error-rate alert only
      fires once hung requests finish
- [ ] (obs) Fix the `AlertmanagerClusterCrashlooping` false positive
      (clock-drift issue, cross-listed in the OOM drill postmortem)
- [ ] (obs) Drill runbook: always drive traffic through the ingress and assert
      the observation channel works before scaling anything

## Interview Q&A

**Q: What is the difference between a liveness and a readiness probe, and why did it matter here?**
**A:** Liveness asks "is the process wedged — should kubelet restart it?";
readiness asks "should this pod receive traffic right now?". They answer
different questions and have opposite failure modes: a bad liveness probe
restarts healthy pods, a missing readiness check sends traffic to unhealthy
ones. Here readiness only read Spring's `readinessState`, which knows nothing
about the database, so the pod stayed Ready during the outage and the ingress
kept routing to an app that could not answer — which is exactly why every
request hung instead of failing fast.

**Q: Why did requests hang for ~30 seconds instead of failing immediately?**
**A:** The request thread calls HikariCP's `getConnection()`, which waits up to
`connectionTimeout` (30 s by default) for a free or creatable connection
before throwing. With postgres gone, every request paid that full wait and
then failed with `Connection is not available, request timed out`. The 11 Dec
logs show it precisely: first WARN at 11:49:29, first ERROR at 11:49:59 —
exactly 30 seconds. Fast failure needs either the readiness check to pull the
pod out of rotation or a much lower connection timeout.

**Q: Why did `PostgresDown` fire within a minute while the app-level error
alert only fired after the fact?**
**A:** They watch different layers. `PostgresDown` reads
`kube_pod_status_ready` from kube-state-metrics — the kubelet's opinion of the
postgres pod, which goes false the moment the pod is deleted, independent of
the broken app. The error-rate alert reads the app's own
`http_server_requests_seconds_count`, and those counters only advance when a
request *completes* — hung requests are invisible until they time out and
finish with a 500. Infrastructure signals give the early warning; application
signals confirmed the blast radius, but only retroactively.
