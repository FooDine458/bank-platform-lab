# Contracts: bank-platform-lab

> **Status: DRAFT — awaiting human approval.**
> Every lane reads these values instead of inventing its own. Per `AGENTS.md`
> section 2, these values must not change without the human's approval.

## 1. Application

| Contract | Value |
|---|---|
| App name | `payment-api` |
| Java package | `com.bankplatform.payments` |
| HTTP port | `8080` |
| Liveness probe | `GET /actuator/health/liveness` |
| Readiness probe | `GET /actuator/health/readiness` |
| Prometheus metrics | `GET /actuator/prometheus` |
| Public API prefix | `/api/v1` |
| Transfer endpoint | `POST /api/v1/transfers` |
| Balance endpoint | `GET /api/v1/accounts/{accountNumber}/balance` |
| History endpoint | `GET /api/v1/accounts/{accountNumber}/transactions` |

## 2. Configuration (environment variables)

The app reads configuration only from these names. The CI/Helm lanes render
them into a ConfigMap (non-secret) and a Secret (secret).

| Variable | Kind | Example | Notes |
|---|---|---|---|
| `DB_HOST` | ConfigMap | `payment-api-postgres` | PostgreSQL service DNS name |
| `DB_PORT` | ConfigMap | `5432` | PostgreSQL port |
| `DB_NAME` | ConfigMap | `payments` | Database name |
| `DB_USER` | ConfigMap | `payments` | Database role |
| `DB_PASSWORD` | Secret | `change-me` | Never committed; GitHub Actions secret |
| `SERVER_PORT` | ConfigMap | `8080` | Must match the Service target port |
| `SPRING_PROFILES_ACTIVE` | ConfigMap | `staging` / `prod` | Selects profile-specific behaviour |

## 3. Images and registry

| Contract | Value |
|---|---|
| Registry | `ghcr.io` |
| Image repository | `ghcr.io/foodine458/bank-platform-lab/payment-api` |
| Tag scheme | `$GITHUB_SHA` short form (immutable); `latest` is never deployed |
| Final image user | UID `10001`, non-root, no shell |

## 4. Kubernetes

| Contract | Value |
|---|---|
| Helm chart | `ci/helm/payment-api` |
| Helm release | `payment-api` |
| Staging namespace | `payments-staging` |
| Production namespace | `payments-prod` |
| Deployment / Service / ConfigMap / Secret | `payment-api`, `payment-api`, `payment-api-config`, `payment-api-secret` |
| Service port | `80` → container port `8080` |
| Ingress class | `traefik` (k3s default) |
| Staging host | `payments.staging.local` |
| Production host | `payments.local` |
| Resource requests | CPU `100m`, memory `256Mi` |
| Resource limits | CPU `500m`, memory `512Mi` |
| Replicas | staging `1`, production `2` |

## 5. Data

| Contract | Value |
|---|---|
| Database | PostgreSQL 16 |
| Database name | `payments` |
| Migration tool | Flyway, files in `app/src/main/resources/db/migration` |
| Seed accounts | `KHQR-0001` (Sokha), `KHQR-0002` (Dara) |
| Currency | `USD` (single currency for the lab) |
| Money type | `NUMERIC(19,2)` in SQL, `BigDecimal` in Java |

## 6. Monitoring (phase 2)

| Contract | Value |
|---|---|
| Monitoring namespace | `monitoring` |
| Prometheus release | `kube-prometheus-stack` |
| Grafana port | `3000` |
| Loki port | `3100` |
| Alert channel | Telegram bot, token in a Kubernetes Secret |

## 7. Pipeline

| Contract | Value |
|---|---|
| Stages (in order) | `ci.yml`: `build → test → sonar → trivy → push → deploy-staging`; then `deploy-prod.yml`: `deploy-prod` |
| Trivy failure policy | fail on `CRITICAL` only |
| Staging deploy | automatic on `main` |
| Production deploy | manual trigger (`workflow_dispatch`) on the `production` environment |
| Deploy runner | deploy jobs run on the self-hosted runner; build/test/sonar/trivy/push on GitHub-hosted runners |
| Secrets source | masked/protected GitHub Actions secrets only |
