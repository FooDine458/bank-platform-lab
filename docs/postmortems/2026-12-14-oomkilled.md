# Postmortem: payment-api OOMKilled — container exceeded its memory limit and crashlooped for 8 minutes

| Field | Value |
|---|---|
| Date | 2026-12-14 |
| Duration | 8 min (cause 09:01:46 → full recovery 09:10:15); user-facing impact: 0 min |
| Severity | SEV-3 (lab drill) |
| Detected by | Alert (`PaymentApiOOMKilled`, critical) — 34 s after the first kill |
| Author | obs lane |
| Drill | Drill 2: OOMKilled pod |

## Summary

The drill lowered the `payment-api` container memory limit from 512Mi to 256Mi,
below the pod's measured steady-state usage (peak 352.6 MiB), so the kernel's
cgroup OOM killer killed the container (exit 137). The replacement pod never
became Ready and entered CrashLoopBackOff with 6 restarts. Three alerts fired
(`PaymentApiOOMKilled`, `PaymentApiPodRestarts`, `PaymentApiDown`) and were
delivered to Telegram. Users saw nothing: the rolling update keeps the old pod
serving until the new one is Ready, so all 983 requests during the drill
returned HTTP 200. The limit was restored at 09:09:40, the original ReplicaSet
was reused, and the alerts resolved.

## Timeline

All times local (Asia/Phnom_Penh).

| Time | Event |
|---|---|
| 08:56 | `kubectl` refused — Colima was not running, the whole k3d cluster was offline (laptop had slept since 11 Dec) |
| 08:57 | `colima start`; k3d containers auto-started; Alertmanager up at 08:57:25 |
| 09:00 | Baseline: app 1/1 Ready, 0 alerts firing, traffic loop started against `/api/v1/accounts/KHQR-0001/balance` |
| 09:00:16 | First patch attempt **rejected** — `--type merge` replaces the whole container object, dropping `image`; deployment unchanged (good: invalid spec fails loudly) |
| 09:01:46 | `--type=strategic` patch applied: memory limit 512Mi → 256Mi; new surge pod created |
| 09:02 | Surge pod boots Spring Boot in 17.79 s, then is **OOMKilled** (exit 137); CrashLoopBackOff escalates — 6 restarts by 09:09 |
| 09:02:20 | `PaymentApiOOMKilled` (critical) and `PaymentApiPodRestarts` (warning) fire → Telegram |
| 09:03:20 | `PaymentApiDown` (critical) fires — `up{payment-api}` is 0 on the crashlooping pod while the old pod stays 1 |
| 09:08:10 | Delivery verified from metrics: `alertmanager_notifications_total{integration="telegram"}` = 8, failures = 0 |
| 09:08:44 | `AlertmanagerClusterCrashlooping` fires — **unrelated false positive**, see "What went poorly" |
| 09:09:40 | Limit restored to 512Mi; because the spec now matches the original, Kubernetes reuses the original ReplicaSet — no new pod |
| 09:10:15 | Crashlooping pod terminated, only the healthy pod remains; `GET /balance` → 200; `PaymentApiOOMKilled` and `PaymentApiDown` resolved |
| ~09:24 | `PaymentApiPodRestarts` resolves on its own once the 15-minute restart window is empty |

## Impact

- **Zero user-facing errors**: 983 requests during the drill, 983 × HTTP 200,
  0 non-200 (traffic log `/tmp/drill2-traffic.log`). The old pod kept serving
  because with 1 replica `maxUnavailable: 25%` floors to 0 — the Deployment only
  swaps pods after the new one is Ready.
- 3 drill alerts + 1 unrelated false positive delivered to Telegram (8+ messages).
- The Deployment sat half-updated for 8 minutes with a crashlooping surge pod.
  If the old pod had failed during that window there would have been no
  fallback — the "safe" rolling update becomes the risk once the old pod is the
  only healthy copy.

## Root cause

Simulated by setting `resources.limits.memory` to 256Mi while cAdvisor measured
the running app at 320–353 MiB working set. The cgroup OOM killer then sends
SIGKILL the moment the container touches the ceiling:

- `kubectl describe pod` → `Last State: Terminated / Reason: OOMKilled / Exit Code: 137`
- peak `container_memory_working_set_bytes` on the doomed pod = **240.4 MiB**
  against the 256 MiB limit; the old pod's peak = **352.6 MiB** (proof the
  original 512Mi limit had ~45% headroom and the drill limit could not work)
- Loki: a complete Spring Boot startup (`Started PaymentApiApplication in
  17.79 s`) followed by **silence** — SIGKILL runs no shutdown hooks and logs
  nothing, which is itself the signature of an OOM kill rather than an app crash
- kubelet event `Back-off restarting failed container payment-api`;
  notably **no `OOMKilling` event surfaced in `kubectl get events`** — the
  authoritative evidence was `describe`'s `lastState`

## What went well

- Detection was automatic and fast: 34 s from first kill to a critical alert,
  with Telegram delivery proven from `alertmanager_notifications_total`
  (8 sent, 0 failed) — not just assumed from log lines.
- The rolling-update design held: users never saw an error while the app
  container was being killed repeatedly.
- Recovery was a single patch; restoring the original spec reused the original
  ReplicaSet instead of churning another pod.
- The full evidence chain held: `kubectl describe` (kernel view) →
  kube-state-metrics (alert view) → cAdvisor metrics (memory view) →
  Loki (log view) → Alertmanager metrics (delivery view).

## What went poorly

- **The cluster was down when the drill started** (Colima stopped after the
  laptop slept). 4 minutes went to bringing it back, and the true baseline was
  never captured on a freshly-booted cluster.
- **The baseline "0 alerts" reading was invalid**: the first port-forward used
  wrong service names (`alertmanager-kube-...` instead of
  `kube-prometheus-stack-alertmanager`) and `curl` on a dead port returned an
  empty body that looked like "no alerts". Wrong service names only surfaced
  when Prometheus queries returned non-JSON. Lesson: assert the tool works
  (`/-/ready`) before trusting a negative result.
- **`PaymentApiDown` fired while users were unaffected.** It watches `up` on
  scrape targets; the crashlooping pod is a target (`up=0`) while the Service
  routes only to Ready endpoints. Target health ≠ user-perceived health —
  alerting on both is deliberate, but the alert text should say so.
- **`AlertmanagerClusterCrashlooping` was a false positive** with 0 pod
  restarts. The raw series showed `process_start_time_seconds` *decreasing*
  ~1 s/min (442.89 → 434.89 over 13 min): the kernel computes `btime =
  now − uptime` live, so every backward clock step in the k3d VM (clock drift
  after the host slept for 3 days) counted as a "restart" to `changes()`.
  Alertmanager itself was healthy the whole time.
- Alertmanager's notify log lines are invisible at the default `info` level —
  delivery had to be verified through metrics instead.

## Action items

- [ ] (obs) Investigate the k3d/Lima VM clock drift after host sleep (chrony
      config) or raise the `AlertmanagerClusterCrashlooping` threshold — a
      false critical erodes trust in the whole alert route
- [ ] (obs) Add a user-impact signal (5xx rate from the traffic/ingress side)
      next to target-level `PaymentApiDown`, and note in its annotation that
      `up=0` does not necessarily mean users are affected
- [ ] (obs) Finish Drill 1's paused database-down postmortem (still open)
- [ ] (ci) Document `maxSurge`/`maxUnavailable` behaviour for Drill 3: a bad
      release crashloops the surge pod while the old one serves — the runbook
      should say when to stop the rollout instead of letting it hang
- [ ] (obs) Enable Alertmanager debug logging during drills (or keep using
      notification metrics) so delivery evidence does not depend on log level

## Interview Q&A

**Q: How do you recognise an OOMKill from the outside, and why does exit code 137 mean it?**
**A:** 137 = 128 + 9, where 9 is SIGKILL — the kernel's cgroup OOM killer sends
SIGKILL when a container exceeds `resources.limits.memory`, because SIGKILL
cannot be caught or handled. The tells are: `kubectl describe pod` showing
`Reason: OOMKilled` in `lastState`, logs that stop mid-life with no shutdown
message (no shutdown hooks run), and `container_memory_working_set_bytes`
climbing to the limit just before the kill. In this repo the alert reads
`kube_pod_container_status_last_terminated_reason{reason="OOMKilled"} == 1`,
which kube-state-metrics exposes directly from the pod status.

**Q: The pod was crashlooping but users got 200 for every request. How?**
**A:** A rolling update creates the new pod as a surge copy first and only
terminates the old one after the new pod passes its readiness probe. With one
replica, `maxUnavailable: 25%` floors to zero, so the old pod was never taken
out of the Service endpoints. The crashlooping pod never became Ready, so the
kube-proxy endpoints list always contained only the healthy old pod. This is
also the drill's hidden risk: for 8 minutes the old pod was the only working
copy, so any failure on it would have been a full outage.

**Q: `PaymentApiDown` fired although every user request succeeded. Is the alert wrong?**
**A:** The alert is technically correct but measures a different thing: it
watches `up` per scrape target, and the crashlooping pod appears as a target
with `up=0` even though the Service only routes to Ready endpoints. Target
health and user-perceived health are two different signals; a complete setup
needs both — this one fires on the former and the drill proved the latter was
fine. The fix is not to delete the alert but to pair it with a user-impact
signal (5xx rate) so the on-call can tell "scrape broken" from "users broken".
