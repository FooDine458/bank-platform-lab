# bank-platform-lab

A small banking payments API that is built, scanned, shipped and operated like a
real service: GitHub Actions → container registry → Helm → k3s, with Prometheus,
Grafana and Loki on top. The application is intentionally small. The point of
this repository is the delivery pipeline, the operational habits and the
documentation that explains both.

## Architecture

```mermaid
flowchart LR
    dev[Developer] -->|push / merge request| gl[GitHub]
    gl -->|build + test| mvn[Maven / JUnit]
    gl -->|quality| sonar[SonarQube]
    gl -->|image scan| trivy[Trivy]
    gl -->|push image| reg[(GHCR)]
    gl -->|Helm deploy| stg[k3s: payments-staging]
    gl -.->|manual approval| prod[k3s: payments-prod]
    stg --> pg[(PostgreSQL)]
    prod --> pg
    stg --> prom[Prometheus]
    prod --> prom
    prom --> graf[Grafana]
    prom --> am[Alertmanager]
    am --> tg[Telegram]
    stg --> loki[Loki]
```

The same chart is rendered twice with different values files. Staging deploys
automatically; production waits for a human to press **approve**. The
production namespace is a gated target that has never been triggered in this
lab — every deployment recorded here is staging, which is the point of the
gate: it exists to be pressed deliberately.

## Stack

| Layer | Choice | Why |
|---|---|---|
| App | Spring Boot 3, Java 21 | Matches the Java services a bank platform team runs |
| Database | PostgreSQL 16 + Flyway | Relational money movement with repeatable migrations |
| Build | Maven (`./mvnw`) | Reproducible builds with a pinned wrapper |
| Image | Multi-stage Dockerfile, distroless-style runtime | Small image, no build tooling in production, non-root |
| CI | GitHub Actions | The pipeline the target role uses |
| Security | SonarQube + Trivy + gitleaks | Static quality, image CVEs, no committed secrets |
| Orchestration | Helm on k3s | Plain Kubernetes primitives with a small footprint |
| Observability | kube-prometheus-stack, Grafana, Loki | Metrics, dashboards, alerts and logs |
| Infrastructure | Terraform + Ansible | Reproducible VM, hardened host, k3s and node_exporter |

## Repository layout

```
app/        Spring Boot service, unit tests, Flyway migrations
ci/         Dockerfile, .github/workflows/ci.yml, Helm chart, postgres manifest
obs/        Helm values, dashboards, alert rules, Telegram alert config
infra/      Terraform, Ansible roles, backup/restore scripts, runbook
scripts/    backup.sh, restore-test.sh
docs/       contracts, learning log, postmortems, this README's sources
```

## Quickstart: from zero to a running lab

### Prerequisites

Java 21, Docker via **Colima** (this lab runs on an ARM laptop — Colima gives
Docker a Linux VM without Docker Desktop's licensing question), `k3d`,
`kubectl`, `helm`. Phase 3 additionally wants `terraform`, `ansible` and
`shellcheck` (installed via Homebrew).

### 1. Start the machine layer

```bash
colima start                      # Docker up; the k3d containers auto-start with it
k3d cluster create bank-lab \
  -p 80:80@loadbalancer \
  -p 443:443@loadbalancer         # first run only
kubectl config use-context k3d-bank-lab
kubectl get nodes                 # expect: bank-lab-server Ready
```

### 2. Deploy the application

CI does this on every push to `main` — the exact `helm upgrade --install`
command lives in `.github/workflows/ci.yml` (job `deploy-staging`) rather than
here, deliberately: **the README describes, the pipeline decides.** To watch a
deploy instead of running one by hand:

```bash
kubectl -n payments-staging get pods -w     # postgres first, then payment-api
```

### 3. Install the monitoring stack

Three Helm releases with values files (never ad-hoc flags) — the full commands,
including the Grafana password and Telegram Secret, are in
[`obs/README.md`](obs/README.md). In short:

```bash
kubectl create namespace monitoring
helm upgrade --install kube-prometheus-stack prometheus-community/kube-prometheus-stack \
  -n monitoring -f obs/kube-prometheus-stack-values.yaml   # dashboard + alerts inside
helm upgrade --install loki grafana/loki -n monitoring -f obs/loki-values.yaml
helm upgrade --install promtail grafana/promtail -n monitoring -f obs/promtail-values.yaml
```

### 4. Verify end to end

```bash
curl -s -H "Host: payments.staging.local" localhost/api/v1/accounts/KHQR-0001/balance
kubectl -n monitoring port-forward svc/kube-prometheus-stack-grafana 3000:80
# → http://localhost:3000 (credentials from the grafana-admin secret), dashboard "payment-api"
```

## Run without a cluster (local development)

Prerequisites: Java 21, Docker (optional for the database), and either Maven or
the local bootstrap in `.tools/` (see below).

```bash
# Start PostgreSQL (only needed for a real end-to-end run)
docker run --rm -d --name payments-db \
  -e POSTGRES_DB=payments -e POSTGRES_USER=payments -e POSTGRES_PASSWORD=payments \
  -p 5432:5432 postgres:16

# Run the unit tests
./mvnw test

# Run the API
DB_HOST=localhost DB_PORT=5432 DB_NAME=payments DB_USER=payments DB_PASSWORD=payments \
  ./mvnw spring-boot:run
```

The first `./mvnw` call uses `MAVEN_HOME` if set, then a local `.tools/` copy,
then `mvn` from `PATH`. `.tools/` is gitignored because it contains machine-local
JDK/Maven/Helm/Terraform downloads.

### Smoke test

```bash
curl -s localhost:8080/actuator/health/readiness
curl -s localhost:8080/api/v1/accounts/KHQR-0001/balance
curl -s -X POST localhost:8080/api/v1/transfers \
  -H 'Content-Type: application/json' \
  -d '{"fromAccount":"KHQR-0001","toAccount":"KHQR-0002","amount":10.00,"reference":"LAB-001"}'
```

## Pipeline

```
ci.yml:        build → test → sonar → trivy → push → deploy-staging
deploy-prod.yml:                      deploy-prod   (manual, workflow_dispatch)
```

- **build/test** compile the service and run the transfer unit tests.
- **sonar** publishes quality results; it does not fail the build in this lab.
- **trivy** fails on `CRITICAL` image findings. The ignore file documents every
  accepted exception.
- **push** stores an immutable short-`$GITHUB_SHA` tag (contracts section 3).
- **deploy-staging** is automatic on `main`; it provisions PostgreSQL, creates the
  Kubernetes Secrets from masked GitHub secrets and then runs `helm upgrade
  --wait`, so a rollout that never becomes Ready turns the job red (that gate
  was exercised in the bad-release drill below).
- **deploy-prod** is a separate workflow nobody can trigger by pushing: a human
  must press **Run workflow** in the Actions tab, and it promotes the image CI
  already built for that commit. That is the change-management step. (GitHub only
  allows required reviewers on environments on a paid plan, so `workflow_dispatch`
  is the gate this lab can enforce for free; the `production` environment still
  records every deployment in the audit trail.)

Build, test, scan and push run on GitHub-hosted runners. The two deploy jobs run
on a **self-hosted runner** on the lab machine, because the k3s cluster lives
inside Docker on that machine and a hosted runner cannot reach it.

Configuration lives in `docs/contracts.md`. Database credentials and the registry
pull token are masked GitHub Actions secrets, materialised as Kubernetes Secrets
at deploy time — never files in this repository.

### Screenshots

The project brief asks for pipeline screenshots. This repository is **private**,
so images only render for people you grant access — commit them under
`docs/images/` and link them in this section. Three captures, about two minutes
with the GitHub web UI:

1. **A green `ci.yml` run** with every stage visible — the first green
   end-to-end run is `48459135722` (10 Dec: build → test → sonar → trivy → push
   → deploy-staging in 1m2s).
2. **The Grafana `payment-api` dashboard** — request rate, error rate, p95
   latency, pod restarts.
3. **A Telegram alert thread** from a drill, showing both the FIRE and the
   RESOLVE message (delivery, not just firing, is the claim being evidenced).

## Observability and incident drills

Alert rules and the dashboard live in `obs/kube-prometheus-stack-values.yaml`
so one `helm upgrade` moves them together. Alerts are delivered to Telegram
(delivery verified through `alertmanager_notifications_total`, not assumed).
Logs are shipped to Loki, whose PVC is the **only** persisted history in the
cluster — Prometheus has no storage and resets on every restart, a gap the
first drill discovered the hard way.

Three drills, three postmortems (template: [`docs/postmortems/TEMPLATE.md`](docs/postmortems/TEMPLATE.md)):

| Drill | Trigger | What it proved | Postmortem |
|---|---|---|---|
| Database down | `scale deploy/payment-api-postgres --replicas=0` | `PostgresDown` fires in 70 s → Telegram; requests hang ~30 s (Hikari) because readiness doesn't check the DB; same pod self-heals in <1 s | [`2026-12-11-database-down.md`](docs/postmortems/2026-12-11-database-down.md) |
| OOMKilled pod | memory limit cut 512Mi → 256Mi (below the 352 MiB measured peak) | exit 137 + CrashLoopBackOff, three alerts fire and resolve, zero user impact | [`2026-12-14-oomkilled.md`](docs/postmortems/2026-12-14-oomkilled.md) |
| Bad release → rollback | `env.DB_HOST=postgres-typo.invalid` through CI's exact `helm upgrade --wait` shape | deploy job goes red at the 5-minute timeout while users see 200s; `helm rollback` restores in 20 s with zero dropped connections | [`2026-12-14-bad-release.md`](docs/postmortems/2026-12-14-bad-release.md) |

## Backups

```bash
sudo bpl-backup          # pg_dump → /opt/bpl-backups, verified, 7-day retention
sudo bpl-restore-test    # restores into a scratch DB, compares row counts, PASS/FAIL
```

The scripts are `scripts/backup.sh` and `scripts/restore-test.sh`, installed by
the Ansible backup role along with a nightly 02:15 cron. Full runbook, including
provisioning the server they run on: [`infra/README.md`](infra/README.md).
The restore test exists because `pg_dump` exiting 0 only means the dump *ran*.

## What I learned

- A pipeline is a product: every stage needs a clear pass/fail rule and a reason.
- Contract-first beats code-first when more than one person (or agent) edits a repo.
- A manual production gate is a technical control, not paperwork.
- Backups are worthless until a restore has been tested.
- **Alerts must be tested end to end.** Firing is not delivery — every drill
  verified the Telegram counter advanced, fire *and* resolve.
- **Target health and user health are different signals.** `PaymentApiDown`
  fired in all three drills while users were fine (or blind to it): alerts need
  to say which one they measure.
- **Slow failure is worse than fast failure.** A readiness probe that ignores
  the database turned an outage into 30-second hangs instead of instant 502s.
- **Persistence is a design decision.** Prometheus had no PVC and lost the
  incident history; Loki had one and let us reconstruct a two-day-old
  postmortem. Observation channels also fail silently — a dead port-forward
  hid a recovery for 111 minutes.

See [`docs/learning-log.md`](docs/learning-log.md) for the interview-style
Q&A behind these claims.

## Documentation index

| Document | Contents |
|---|---|
| [`docs/contracts.md`](docs/contracts.md) | Ports, env vars, image names, namespaces, pipeline stages — the single source of truth between lanes |
| [`docs/learning-log.md`](docs/learning-log.md) | Interview-style Q&A accumulated per task, plus debugging stories |
| [`docs/postmortems/`](docs/postmortems/) | Three drill postmortems and the template they follow |
| [`obs/README.md`](obs/README.md) | Monitoring install, verify steps, alert wiring |
| [`infra/README.md`](infra/README.md) | Phase 3 runbook: Terraform → Ansible → backup/restore |
