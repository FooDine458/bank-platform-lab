# Learning log

Interview-style notes for every finished task. Each entry is deliberate: it is
written the way I would explain the decision out loud in a technical interview.

## Phase 0: Planning and contracts

**Q: Why does this repo define contracts before writing code?**
**A:** Five lanes (app, ci, obs, infra, docs) have to agree on ports, environment
variable names, image names and namespaces. If each lane invents its own, the
first deployment fails on a mismatch that looks like a bug. `docs/contracts.md`
is the single source of truth, and changing it needs human approval because it
affects every lane at once.

**Q: Why is the production deploy a manual GitHub Actions job?**
**A:** Banks separate "build it" from "release it". A manual environment gate in
GitHub Actions is the change-management gate: the artifact is already built and
scanned, but a human decides when it reaches customers. It also gives the
pipeline a natural rollback point.

## Phase 1: Application

**Q: Why does a transfer lock both accounts with SELECT FOR UPDATE?**
**A:** Moving money is a read-modify-write: read the balance, check funds, debit,
credit. Without a row lock two concurrent transfers could both read the same
balance and each commit, so money disappears. `PESSIMISTIC_WRITE` issues
`SELECT ... FOR UPDATE`, which serialises transfers on the same account.
`Account` also carries a `@Version` optimistic lock as a second line of defence
for reads outside the transfer path.

**Q: Why is the transfer method pure business logic with no SQL visible?**
**A:** JPA dirty-checks the account entity, so changing `balance` and flushing
writes the UPDATE automatically. Only the audit row needs an explicit save,
inside the same transaction. That keeps the money movement and the audit record
atomic, which is the property a bank cares about most.

**Q: Why are amounts `BigDecimal` with `NUMERIC(19,2)` and not `double`?**
**A:** Binary floats cannot represent decimals like 0.10 exactly, so repeated
arithmetic drifts by fractions of a cent. Money in SQL is `NUMERIC(19,2)` and in
Java is `BigDecimal`; validation uses `compareTo` because `0.00` and `0` differ
in scale. This is a classic interview trap and it maps one to one to what this
repo does.

## Phase 1: CI/CD and Kubernetes

**Q: Why does the Dockerfile use a multi-stage build instead of one image?**
**A:** The first stage (Maven + JDK) compiles the jar and is thrown away; the second
stage copies only the fat jar onto a JRE image. That keeps the final image small
and removes build tooling, the package manager and the source code from the
runtime footprint, which shrinks the attack surface that Trivy scans. The final
stage also creates user UID 10001 and switches to it with `USER`, so the
container never runs as root — required by `docs/contracts.md`.

**Q: Why does Trivy fail the pipeline but SonarQube does not?**
**A:** Trivy scans the container image for known vulnerabilities; a CRITICAL CVE
in the base image means a deployable artifact contains a known exploit, so the
pipeline must stop. SonarQube measures code quality and maintainability, which
is subjective and team-owned; failing the pipeline on it would block deploys for
style debates. The README therefore says SonarQube "does not fail the build"
while Trivy is a hard gate.

**Q: Why are ConfigMap and Secret separate Helm templates?**
**A:** A ConfigMap holds non-secret configuration (`DB_HOST`, `DB_PORT`,
`SERVER_PORT`, …) and a Secret holds `DB_PASSWORD`. Kubernetes encodes Secrets
in base64 (not encryption at rest unless configured), but the separation still
matters: the CI pipeline injects the password from a masked GitHub Actions
secret at deploy time, and nothing secret is ever committed to the repository.
The app reads both through environment variables, so the code doesn't know or care
which is which.

**Q: Why is `deploy-prod` a manual environment gate in GitHub Actions?**
**A:** It is the change-management gate. The image is already built, scanned by
Trivy and pushed with an immutable short-SHA tag, but a human must approve the
`production` environment in GitHub before it reaches production. That separates
"build it" from "release it" and gives the pipeline a natural rollback point:
if staging looks bad, production simply isn't promoted.

## Phase 2: Monitoring and incident drills

<!-- entries appended as obs tasks finish -->

## Phase 3: Infrastructure as code

<!-- entries appended as infra tasks finish -->
