# Postmortem: <one-line title, e.g. "Database down: transfers returned 500 for 6 minutes">

| Field | Value |
|---|---|
| Date | YYYY-MM-DD |
| Duration | <time from cause to full recovery> |
| Severity | SEV-2 / SEV-3 (lab drill) |
| Detected by | Alert (`<alert name>`) / dashboard / human |
| Author | obs lane |
| Drill | Drill N: <name> |

## Summary

<2-4 sentences: what broke, how it was noticed, how it was fixed. A reader who
knows nothing about the system should understand the incident from this alone.>

## Timeline

All times local (Asia/Phnom_Penh). Use `kubectl`, Prometheus and Loki evidence.

| Time | Event |
|---|---|
| HH:MM | <action taken / signal observed> |
| HH:MM | <alert fired / error appeared> |
| HH:MM | <root cause identified> |
| HH:MM | <fix applied> |
| HH:MM | <verified recovery> |

## Impact

- <what users/systems saw, e.g. "all transfers returned 500">
- <how long, how many requests affected — pull numbers from Prometheus>

## Root cause

<the actual technical cause, in plain sentences. Link the evidence: metric
name, log line, kubectl output.>

## What went well

- <e.g. "the alert fired within 2 minutes, before anyone noticed manually">

## What went poorly

- <e.g. "the first alert expression never fired because the target disappeared
  instead of going down — see the learning-log entry>

## Action items

- [ ] <follow-up, with the lane that owns it, e.g. "(app) add a readiness
      check that fails when the DB pool is exhausted">
- [ ] ...

## Interview Q&A

<1-3 entries, the same style as docs/learning-log.md — this section is why the
postmortem exists (AGENTS.md section 6).>
