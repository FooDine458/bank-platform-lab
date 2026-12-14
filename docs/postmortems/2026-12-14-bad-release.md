# Postmortem: bad release — typo'd DB_HOST crashlooped the new pod for 6.5 minutes, rolled back with helm

| Field | Value |
|---|---|
| Date | 2026-12-14 |
| Duration | 6 m 26 s (bad upgrade 09:57:49 → rollback verified 10:04:15); user-facing impact: 0 min |
| Severity | SEV-3 (lab drill) — no user impact thanks to the rolling-update gate, but the release was failed and stuck |
| Detected by | CI gate (`helm upgrade --wait` timed out and failed the deploy job) + alerts `PaymentApiPodRestarts` (31 s) and `PaymentApiDown` (91 s) |
| Author | obs lane |
| Drill | Drill 3: bad release, `helm rollback` |

## Summary

A deploy carrying a typo'd `env.DB_HOST=postgres-typo.invalid` was applied with
the same command shape CI uses, including `--wait --timeout 5m`. The new surge
pod failed at startup (`UnknownHostException` in Flyway), so it never became
Ready: `--wait` timed out after exactly 5 minutes, the upgrade was marked
`failed`, and the deploy job would have gone red. Users noticed nothing — with
one replica, `maxUnavailable` floors to 0, so the old pod kept serving all 289
requests during the failed release. `helm rollback payment-api 13` restored
revision 13's manifest as revision 15; because the template matched the
original ReplicaSet, Kubernetes reused it and the old pod was never
restarted. Alerts resolved and traffic stayed at 200 throughout.

## Timeline

All times local (Asia/Phnom_Penh).

| Time | Event |
|---|---|
| 09:57:11 | Baseline: traffic loop on the ingress, only `Watchdog` firing, Telegram counter = 21 |
| 09:57:49 | `helm upgrade` with `env.DB_HOST=postgres-typo.invalid` (CI's exact flags, `--wait --timeout 5m`); revision 14 created |
| ~09:58:00 | Surge pod `7f566fb8cf-l5w52` starts, image pulls fine, Flyway opens a connection → `java.net.UnknownHostException: postgres-typo.invalid` → process exits → CrashLoopBackOff (5 restarts by 10:03) |
| 09:58:20 | `PaymentApiPodRestarts` (warning) fires → Telegram — 31 s after the upgrade |
| 09:59:20 | `PaymentApiDown` (critical) fires → Telegram — the crashlooping pod is a scrape target with `up=0` |
| 09:57:49 → 10:02:49 | **289 requests, 289 × HTTP 200** — the old pod served every one |
| 10:02:49 | `helm --wait` times out: `UPGRADE FAILED: resource Deployment ... not ready. status: InProgress, message: Pending termination: 1` — revision 14 saved with status `failed` (this is the deploy job going red) |
| 10:04:15 | `helm rollback payment-api 13` → `Rollback was a success!` — revision 15 `deployed`, rollout complete |
| 10:04:16 | Original pod `c4rxp` untouched (2 d 20 h old, 0 restarts); bad pod terminated; traffic 40 × 200 and `GET /balance` → 200 |
| ~10:10 | `PaymentApiDown` resolves (the dead pod's `up` series ages out of the 5 m window) |
| ~10:18 | `PaymentApiPodRestarts` resolves (15 m restart window empty) |

## Impact

- **Zero user-facing errors:** 329 requests across the whole drill, all HTTP
  200 (289 during the failed release + 40 after rollback).
- The **deploy pipeline failed** at 10:02:49 — with `--wait`, helm couples job
  success to rollout success, which is the point: CI caught a release that
  users could not see.
- The cluster sat in a **failed-but-serving** state for 6 m 26 s: release
  status `failed`, deployment half-updated, old pod the only working copy.
  Nothing auto-rolls-back; a human ran the rollback.

## Root cause

An injected configuration typo: `DB_HOST=postgres-typo.invalid` (the reserved
`.invalid` TLD fails DNS resolution instantly). The app reads `DB_HOST` at
startup to build its JDBC URL, Flyway's `JdbcUtils.openConnection` threw
`java.net.UnknownHostException`, and Spring exited — no server ever listened,
so liveness/readiness both failed and kubelet entered CrashLoopBackOff. The
image itself was fine (pulled from cache), isolating the failure to config —
which is exactly what a bad values change looks like in production.

Detection had three independent layers, all of which worked:

1. **The deploy gate:** `helm upgrade --wait` waits for the rollout to become
   Ready; a crashlooping surge pod never does → 5 m timeout → non-zero exit →
   red job → release recorded as `failed`.
2. **The alerts:** `PaymentApiPodRestarts` in 31 s, `PaymentApiDown` in 91 s,
   both delivered to Telegram.
3. **The audit trail:** `helm history` shows 13 `deployed` → 14 `failed` →
   15 `deployed` (Rollback to 13).

## What went well

- **Rollback was one command and effectively free:** `helm rollback` re-applies
  the old manifest as a new revision; since the template matched the original
  ReplicaSet, Kubernetes reused it — the serving pod was never restarted, so
  not a single in-flight connection dropped (traffic: 40/40 × 200 immediately
  after).
- The rolling-update gate held again (third drill in a row): surge-first,
  readiness-gated swap means a bad release costs the pipeline, not the user.
- `helm history` gave a complete, human-readable audit trail of the incident
  without any extra tooling.
- Alert timing (31 s / 91 s) beat the helm timeout (5 m) — on-call would know
  before the pipeline even finished failing.

## What went poorly

- **A critical alert fired while users were completely fine.** `PaymentApiDown`
  watches `up` per scrape target; the bad surge pod is a target (`up=0`) while
  the Service routed only to the healthy old pod. This is the third drill where
  target-level health diverged from user-perceived health — the alert text
  should say which one it measures (action item cross-listed in the drill 1
  postmortem).
- **Nothing auto-rolls-back.** A failed `--wait` leaves the cluster
  half-updated with the old pod serving; recovery depended on a human noticing
  and running `helm rollback`. For a lab that is fine; for production the
  runbook (or an automated post-deploy gate) should be explicit.
- **The stuck release is a silent single point of failure.** For 6.5 minutes
  the old pod was both the only server and the reason the release looked
  "half-applied" — if it had died, the typo would have become a full outage.
- helm's waiter message `Pending termination: 1` is misleading: nothing was
  terminating — it meant "1 pod not yet available". Reading it wrong would
  send an on-call down the wrong path.

## Action items

- [ ] (ci) Document (or automate) the recovery step for a failed deploy:
      `helm history` → identify last `deployed` revision → `helm rollback <rev>`;
      consider a post-deploy gate that auto-rolls-back when `--wait` fails
- [ ] (obs) Same as drill 1/2: pair `PaymentApiDown` with a user-impact signal
      and label the alert with what it actually measures
- [ ] (docs) Add the rollback runbook to the README's operations section —
      `obs/README.md` already says releases are "rolled back with helm
      rollback", but the exact commands and revision-selection step are new
      material worth one paragraph
- [ ] (ci) Note in the pipeline docs that `--wait` is load-bearing: without it
      a bad release produces a green job and a broken cluster

## Interview Q&A

**Q: What does `helm rollback` actually do — is it an undo?**
**A:** It is not a revert of state; it is a new upgrade. Helm takes the target
revision's stored manifest (the config, not the diff), renders it, and applies
it as a *new* revision — here 15, labelled "Rollback to 13" — leaving 13 and
the failed 14 in the history for audit. Kubernetes then reconciles toward that
manifest. In this case the restored template matched the original
ReplicaSet's, so the scheduler saw no difference: the crashlooping pod was
scaled away and the already-serving pod was left alone, which is why the
rollback dropped zero connections.

**Q: The release failed, yet users never saw an error. How?**
**A:** The Deployment uses a rolling update with one replica, so
`maxUnavailable: 25%` floors to zero: the new pod must become Ready before the
old one is removed, and readiness gates the swap. The bad pod never passed
readiness (it could not even start a server), so the old pod stayed in the
Service endpoints the whole time. The failure was absorbed by the deploy
process — `helm --wait` timed out and the job went red — instead of by users.
The trade-off: for 6.5 minutes the old pod was the only working copy.

**Q: Three different systems reported this incident. Why do you need all three?**
**A:** They answer different questions at different speeds. The **alert**
(31–91 s) tells a human "something is wrong" fastest, but not *what* — it
could be traffic, nodes, or a deploy. The **pipeline gate** (5 m) says "the
release did not achieve its intent" and blocks promotion — it is the only one
that ties the failure to the change. `helm history` is the **audit trail**:
which revision, when, what happened, and what restored service. In an
interview-worthy incident response you use the alert to notice, the pipeline
to explain, and the history to prove.
