# obs/ — monitoring stack (phase 2)

Everything the obs lane owns, per `AGENTS.md` section 3. Installed **with Helm
values files, never ad-hoc flags**; shared names come from `docs/contracts.md`
section 6 (`monitoring` namespace, `kube-prometheus-stack` release, Grafana
`:3000`, Loki `:3100`, Telegram in a Secret).

## What gets installed

| Component | Release | Chart | Values file |
|---|---|---|---|
| Prometheus + Grafana + Alertmanager + exporters | `kube-prometheus-stack` | `prometheus-community/kube-prometheus-stack` | `kube-prometheus-stack-values.yaml` |
| Log aggregation | `loki` | `grafana/loki` | `loki-values.yaml` |
| Log shipper (DaemonSet) | `promtail` | `grafana/promtail` | `promtail-values.yaml` |

The payment-api dashboard, the ServiceMonitor and the alert rules are all
**inside** `kube-prometheus-stack-values.yaml` so one `helm upgrade` moves the
whole stack together.

## Install (from the repo root)

```bash
kubectl create namespace monitoring

# Grafana admin credentials — generated, never committed:
kubectl -n monitoring create secret generic grafana-admin \
  --from-literal=admin-user=admin \
  --from-literal=admin-password="$(openssl rand -hex 12)"

# Telegram receiver — replace the two placeholders first (see top of the file):
sed -e 's/TELEGRAM_BOT_TOKEN/<bot-token>/' \
    -e 's/TELEGRAM_CHAT_ID/<chat-id>/' \
    obs/alertmanager/alertmanager.yml \
  | kubectl -n monitoring create secret generic alertmanager-config \
      --from-file=alertmanager.yml=/dev/stdin

helm upgrade --install kube-prometheus-stack prometheus-community/kube-prometheus-stack \
  -n monitoring -f obs/kube-prometheus-stack-values.yaml
helm upgrade --install loki grafana/loki \
  -n monitoring -f obs/loki-values.yaml
helm upgrade --install promtail grafana/promtail \
  -n monitoring -f obs/promtail-values.yaml
```

## Verify

```bash
# all targets up, including payment-api scraping /actuator/prometheus
kubectl -n monitoring get prometheus -o wide
kubectl port-forward -n monitoring svc/kube-prometheus-stack-prometheus 9090 &
curl -s 'localhost:9090/api/v1/targets' | grep -o '"health":"[a-z]*"' | sort | uniq -c

# alert rules loaded (6 payment-api rules + the chart defaults)
curl -s localhost:9090/api/v1/rules | grep -o '"name":"PaymentApi[A-Za-z]*"\|"name":"PostgresDown"'

# dashboard present (sidecar picked up the ConfigMap)
kubectl -n monitoring get cm -l grafana_dashboard=1

# logs queryable
kubectl port-forward -n monitoring svc/grafana 3000 &
# Grafana → Explore → datasource "Loki" → {namespace="payments-staging"}
```

Grafana admin password: `kubectl -n monitoring get secret grafana-admin -o jsonpath='{.data.admin-password}' | base64 -d`.

## How alerting flows

```
Prometheus rule (additionalPrometheusRulesMap in values)
  → Alertmanager (config from Secret alertmanager-config, referenced by
    alertmanager.alertmanagerSpec.configSecret)
    → Telegram bot → your chat
```

The bot token exists in exactly one place: the `alertmanager-config` Secret.
`helm get values` and the git history never contain it. `telegram-secret.example.yaml`
documents the Secret's shape.

## Drills

The three drills live in `docs/postmortems/` (template:
`docs/postmortems/TEMPLATE.md`). Each drill: break → observe alert/dashboard/log
evidence → restore → verify → write the postmortem. Commands are recorded in the
postmortem itself so the whole exercise is reproducible.

## Why these choices (interview notes)

- **ServiceMonitor over static scrape config**: pod IPs change on every
  reschedule; service discovery keeps the target list correct for free.
- **Rules in `additionalPrometheusRulesMap`**: versioned with the release,
  reviewed in the MR, rolled back with `helm rollback` — no `kubectl apply` drift.
- **Alertmanager config in a Secret, values only reference its name**: secrets
  in values end up in `helm get values`, release Secrets and often git.
- **`job=~".*payment-api.*"` in expressions**: deliberately loose so the rules
  survive whatever job label prometheus-operator generates; tightened only after
  verifying the real label on the live target.
- **k3s control-plane monitors disabled**: no Endpoints objects exist for them,
  so the default monitors would show permanently DOWN targets.
