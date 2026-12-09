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
automatically; production waits for a human to press **approve**.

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
ci/         Dockerfile, .github/workflows/ci.yml, Helm chart
obs/        Helm values, dashboards, alert rules, postmortems (phase 2)
infra/      Terraform, Ansible, backup/restore scripts (phase 3)
docs/       contracts, learning log, architecture notes
```

## Run locally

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

`build → test → sonar → trivy → push → deploy-staging → deploy-prod`

- **build/test** compile the service and run the transfer unit tests.
- **sonar** publishes quality results; it does not fail the build in this lab.
- **trivy** fails on `CRITICAL` image findings. The ignore file documents every
  accepted exception.
- **push** stores an immutable `$GITHUB_SHA` short tag.
- **deploy-staging** is automatic on `main`.
- **deploy-prod** is manual and protected: the change-management step.

Configuration lives in `docs/contracts.md`. Database credentials are masked
GitHub Actions secrets and a Kubernetes Secret, never files in this repository.

## Operations

Phase 2 adds `kube-prometheus-stack` and Loki through Helm values files, a
Grafana dashboard for request rate, error rate, p95 latency and pod restarts,
Telegram alerts, and three incident drills with postmortems. Phase 3 adds the
Terraform/Ansible provisioning and the backup/restore scripts.

## What I learned

- A pipeline is a product: every stage needs a clear pass/fail rule and a reason.
- Contract-first beats code-first when more than one person (or agent) edits a repo.
- A manual production gate is a technical control, not paperwork.
- Backups are worthless until a restore has been tested.

See `docs/learning-log.md` for the interview-style notes behind these claims.
