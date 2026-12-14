# Phase 3: Infrastructure as code and server hardening

Everything here turns a fresh AWS Academy Learner Lab account into a hardened
single-node k3s server, provisioned by **Terraform**, configured by
**Ansible**, and backed up by two shell scripts. It is the third and final
phase of the project: Phases 1–2 built the pipeline, the app and the
observability; this phase is the real server underneath them.

> **Status: written and validated, not yet applied.** All four pre-MR checks
> pass (`terraform fmt -check`, `terraform validate`, `ansible-lint` at the
> `production` profile, `shellcheck`), but there is no AWS account to create
> the server with — so no `terraform apply` has been run and no playbook has
> touched a real machine yet. Everything below is the runbook for when an
> account exists (or for a local Ubuntu VM, which the playbook also works on).

```
                     ┌──────────── AWS Learner Lab (ap-southeast-1) ────────────┐
  laptop             │  default VPC, one public subnet                          │
 ┌──────────┐        │  ┌──────────── aws_security_group/bpl-node ───────────┐  │
 │ ansible  │  SSH   │  │ 22 (admin)  80/443 (web)     6443 ✗ not exposed   │  │
 │ terraform├────────┼─►│                                                       │  │
 │ kubectl  │        │  │  ┌───────────── aws_instance: bpl-node (t2.small) ─┐ │  │
 └──────────┘        │  │  │  UFW (default deny) + fail2ban                 │ │  │
                     │  │  │  Nginx :443 TLS ──► 127.0.0.1:30080            │ │  │
   https://<ip> ─────┼─┼─►│  k3s (no Traefik): payment-api + postgres        │ │  │
                     │  │  node_exporter :9100 ◄─ Prometheus (pod, 10.42/16)│ │  │
                     │  │  cron 02:15 → /opt/bpl-backups/*.sql.gz           │ │  │
                     │  └───────────────────────────────────────────────────┘ │  │
                     └───────────────────────────────────────────────────────┘  │
```

## Layout

| Path | Purpose |
|---|---|
| `infra/terraform/` | VPC lookup, Security Group, key pair, one EC2 instance, outputs |
| `infra/ansible/site.yml` | One entry point: `common` → `nodes` → `backup` |
| `infra/ansible/roles/common` | admin user, key-only SSH, UFW, fail2ban |
| `infra/ansible/roles/nodes` | k3s, Nginx + self-signed TLS, node_exporter, kubeconfig |
| `infra/ansible/roles/backup` | installs `scripts/*.sh` + nightly cron |
| `scripts/backup.sh` | `pg_dump` → gzip, verified, pruned |
| `scripts/restore-test.sh` | restores into a scratch DB, compares row counts |

## Why these choices (interview answers)

- **Local Terraform state, never an S3 backend.** Learner Lab hands out new
  temporary credentials every session; an S3 backend needs stable keys and
  would fail on the next login. State is also gitignored.
- **No credentials anywhere in the repo.** They come from
  `aws configure export-credentials` into the environment.
- **Default VPC reused** — a single node gains nothing from its own VPC, and
  Learner Lab quotas are small.
- **`t2.small`, not `t2.micro`** — 1 GiB cannot hold k3s + Spring Boot
  (352 MiB peak) + PostgreSQL.
- **Two firewalls.** The Security Group is the cloud perimeter; UFW is the
  host-level one. Either can fail without the box going open.
- **6443 is never exposed.** kubectl goes over an SSH tunnel to
  `127.0.0.1:6443`, so the Kubernetes API has no public attack surface.
- **Self-signed TLS** — Learner Lab gives no domain, so Let's Encrypt is not
  an option; you demo the trust chain by hand.

## Prerequisites

- `terraform` >= 1.6, `ansible` >= 2.14, `ansible-lint`, `shellcheck`
- An AWS Academy **Learner Lab** (Canvas) account
- The lab SSH key pair (created once):

```bash
ssh-keygen -t ed25519 -f ~/.ssh/bpl-infra -N "" -C "bpl-infra"
```

## Step 1 — credentials (every session)

Learner Lab credentials **rotate each lab session**. From the Learner Lab
console, copy the AWS CLI JSON, then:

```bash
# paste the console's credentials file, then:
aws configure export-credentials --profile learner --format env > /tmp/bpl-creds
source /tmp/bpl-creds        # exports AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY / AWS_SESSION_TOKEN
aws sts get-caller-identity  # sanity check: you should see your lab account
```

## Step 2 — provision the VM

```bash
cd infra/terraform
terraform init                # downloads providers (no credentials needed)
terraform plan
terraform apply               # ~2 minutes
terraform output              # public_ip, ssh_command, app_url
```

> **Credit warning:** the instance bills against your lab credit while it
> runs. `terraform destroy` when you are done for the day (AGENTS.md section 5
> requires asking a human before `apply`/`destroy`).

> The public IP is auto-assigned, so **stop/start changes it** — re-read it
> with `terraform output` and regenerate the inventory in step 3.

## Step 3 — configure with Ansible

```bash
cd ../..
IP=$(terraform -chdir=infra/terraform output -raw public_ip)
sed "s/EIP_IP/$IP/" infra/ansible/inventory.ini.example > /tmp/bpl-inventory.ini

ansible-playbook -i /tmp/bpl-inventory.ini infra/ansible/site.yml
```

The playbook is idempotent — re-run it any time. It:

1. creates `bpladmin` with your key, disables password/root SSH,
2. enables UFW (default deny; 22/80/443 allowed, 9100 scoped to the pod CIDR),
3. starts fail2ban with an sshd jail,
4. installs k3s **without** Traefik (Nginx owns 80/443),
5. installs node_exporter (host metrics for Prometheus),
6. generates the self-signed cert and configures Nginx,
7. drops a kubeconfig into `~bpladmin/.kube/config` (points at 127.0.0.1:6443),
8. installs the backup scripts and a nightly 02:15 cron.

## Step 4 — kubectl access

Either run commands remotely (simplest):

```bash
ssh -i ~/.ssh/bpl-infra bpladmin@$IP kubectl get nodes
```

or tunnel and drive kubectl/helm from the laptop:

```bash
ssh -i ~/.ssh/bpl-infra -N -L 6443:127.0.0.1:6443 bpladmin@$IP &
scp bpladmin@$IP:.kube/config /tmp/bpl-kubeconfig
export KUBECONFIG=/tmp/bpl-kubeconfig
kubectl get nodes
```

## Step 5 — deploy the app (smoke test)

The same manifests CI uses work on k3s. The app Service is exposed as a
**NodePort** so Nginx's `proxy_pass http://127.0.0.1:30080` finds it:

```bash
export KUBECONFIG=/tmp/bpl-kubeconfig
kubectl create namespace payments-staging
kubectl -n payments-staging apply -f ci/manifests/postgres.yaml
kubectl -n payments-staging rollout status deploy/payment-api-postgres --timeout=180s
# ghcr-pull secret: create it from your GHCR token (never commit it)
helm upgrade --install payment-api ci/helm/payment-api -n payments-staging \
  -f ci/helm/payment-api/values.yaml \
  --set image.tag=<short-sha> \
  --set imagePullSecrets[0].name=ghcr-pull \
  --set env.DB_PASSWORD=<from the postgres secret> \
  --set service.type=NodePort --set service.nodePort=30080 \
  --set ingress.host=payments.staging.local \
  --wait --timeout 5m
```

Verify TLS end to end (the certificate is self-signed, hence `-k`):

```bash
curl -sk https://$IP/api/v1/accounts/KHQR-0001/balance
# or with the hostname, matching the cert SAN:
curl -sk --resolve payments.staging.local:443:$IP https://payments.staging.local/
```

## Step 6 — backup and restore test

```bash
ssh -i ~/.ssh/bpl-infra bpladmin@$IP sudo bpl-backup
ssh -i ~/.ssh/bpl-infra bpladmin@$IP sudo bpl-restore-test
```

Expected output ends with:

```
[restore] PASS: row counts match the live database
```

`bpl-restore-test` restores into `payments_restore_test`, compares
`account` / `transaction` counts against the live database, and drops the
scratch DB afterwards (a `trap` guarantees the drop even on failure).

## Cleanup (save credit)

```bash
helm uninstall payment-api -n payments-staging
kubectl delete namespace payments-staging
cd infra/terraform && terraform destroy
```

## Pre-MR checks (AGENTS.md section 7)

```bash
terraform -chdir=infra/terraform fmt -check
terraform -chdir=infra/terraform validate
ansible-lint infra/ansible/
shellcheck scripts/*.sh
```
