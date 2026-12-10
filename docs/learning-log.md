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
**A:** Banks separate "build it" from "release it". A manually triggered job —
`workflow_dispatch` in this repo, because environment reviewers need a paid
GitHub plan — is the change-management gate: the artifact is already built and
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

**Q: Why is `deploy-prod` a separate workflow instead of a job in `ci.yml`?**
**A:** It is the change-management gate, and the gate has to be real. The first
design put it in `ci.yml` behind `environment: production`, but GitHub only
allows required reviewers on environments on a paid plan — the API answered
`422: billing plan does not support the required reviewers protection rule`, so
on the free plan that job would have run automatically on every push while the
README claimed a human approved it. `workflow_dispatch` costs nothing and cannot
be triggered by a push: someone has to open the Actions tab and press **Run
workflow**. The job still declares `environment: production` so every deployment
is recorded there, and adding reviewers later needs no change. It also rebuilds
nothing — the tag is the commit CI already built, tested and scanned, so the gate
promotes an artifact instead of producing a new one.

**Q: Why is `IMAGE_REPO` computed in a `run` step instead of in the workflow
`env:` block?**
**A:** Because GitHub Actions expression functions are only `contains`,
`startsWith`, `endsWith`, `format`, `join`, `toJSON`, `fromJSON` and
`hashFiles` — there is no `toLower()`. Docker and ghcr.io require lowercase
image names, and a GitHub owner like `FooDine458` is mixed case, so the
lowercasing has to happen in the shell: `tr '[:upper:]' '[:lower:]'` writes the
result to `$GITHUB_ENV`, and later steps in the same job read it back as
`env.IMAGE_REPO`.

**Bug story: the workflow never started.**
**Symptom:** pushing to `main` produced no runs at all, only a workflow parse
error pointing at line 18: `undefined function "toLower"`.
**Cause:** the image name was declared once in the global `env:` using
`${{ toLower(github.repository_owner) }}`. Workflow files are parsed and their
expressions validated before any job is scheduled, so one unknown function
kills the entire pipeline — no job ran, which is why the failure looked like
"nothing happened" instead of a red job.
**Fix:** keep only the constants (`IMAGE_REGISTRY`, `APP_NAME`) in `env:` and
build `IMAGE_REPO` per job with `tr`, then `docker run --rm -v "$PWD":/repo
rhysd/actionlint:latest` to prove it: the committed file fails with
`undefined function "toLower"`, the fixed file exits 0. The simulated command
prints `ghcr.io/foodine458/bank-platform-lab/payment-api`, exactly
`docs/contracts.md` section 3.

**Q: Why do `push`, `deploy-staging` and `deploy-prod` each recompute the same
image name?**
**A:** Jobs run on separate runners and share nothing by default — a variable
written to `$GITHUB_ENV` is visible only to later steps of the job that wrote
it. Cross-job communication goes through artifacts, job outputs or the pushed
image itself, and a string like an image repository is not worth plumbing as a
job output. Recomputing a pure, deterministic value from `GITHUB_REPOSITORY` in
each job is simpler and cannot drift, as long as all three use the identical
construction.

**Bug story: the container started and died instantly.**
**Symptom:** the pod sat in `CrashLoopBackOff` with `Error: Unable to access
jarfile /app.jar`, while `kubectl get pods` showed the image had pulled fine.
**Cause:** `WORKDIR /app` followed by `COPY ... app.jar` puts the jar at
`/app/app.jar`, but `ENTRYPOINT ["java", "-jar", "/app.jar"]` pointed at the
filesystem root. The build never failed because a wrong path is not an error at
build time — and no job in the pipeline had ever started the container, so
nothing was in a position to notice.
**Fix:** made the `ENTRYPOINT` path absolute and added `RUN test -f /app/app.jar`
right after the `COPY`, so a missing jar now fails `docker build` (the `build`
job) instead of failing a deploy. Verified with `docker run --rm --entrypoint sh
payment-api:local -c "ls -la /app/app.jar"` before importing the image into k3s.

**Q: Why did Trivy, SonarQube and the unit tests all pass on an image that
cannot run?**
**A:** Each checks a different property. The tests exercise code on the JVM,
SonarQube reads source for maintainability, Trivy looks for known CVEs — none of
them executes the container. A pipeline is only as good as the questions it asks,
so the fix was two-fold: an assertion inside the Dockerfile for the invariant that
matters (`/app/app.jar` exists), and a smoke test that actually runs the image.
That is the real lesson: green pipeline ≠ working software.

**Q: Why do only the deploy jobs run on a self-hosted runner?**
**A:** The cluster is a k3s node inside Docker on this laptop, reachable only
from this machine; a GitHub-hosted runner lives in Microsoft's datacentre and
would dial `localhost` of a machine that is not its own. Build, test, scan and
push need nothing but a JDK and Docker, so they stay on GitHub-hosted runners
where they are reproducible and cost minutes instead of leaving a daemon running
on my laptop. Only the jobs that must touch the cluster move to `runs-on:
self-hosted` — and once Phase 3 provisions a VM, they move back.

**Bug story: the pull secret worked and the pull still failed.**
**Symptom:** `deploy-staging` timed out in `helm --wait`, and the pod event said
`Failed to pull image ...: no match for platform in manifest: not found`.
**Cause:** `docker/build-push-action` on a GitHub-hosted x86 runner published an
`amd64`-only image, while the lab k3s node runs on Apple Silicon (`arm64`).
containerd asks for the image in its own platform, finds no match in the manifest
list and refuses — so the error looks like an authentication problem but has
nothing to do with the `ghcr-pull` Secret that had just been created
successfully one step earlier.
**Fix:** `platforms: linux/amd64,linux/arm64` plus `docker/setup-qemu-action`,
because the two clusters differ: this laptop's k3s is ARM64 and the Phase 3 AWS
VMs are x86_64, so a single-platform image would break one of them by design. The
Maven layer is now built twice (once emulated), so `cache-from/cache-to: type=gha`
keeps it warm between runs.
**Lesson:** read the *first* error in the chain. `ImagePullBackOff` is a symptom
with many causes; the event line underneath it named the real one.

**Q: Why does the pipeline need a GitHub Actions cache for the image build?**
**A:** The Dockerfile copies `pom.xml` and runs `dependency:go-offline` before the
source, so dependency resolution is meant to be cached — but a GitHub-hosted
runner is thrown away after every run, and without `cache-from: type=gha` each
pipeline rebuilt Maven and the emulated ARM64 half from zero. The cache makes the
expensive layers survive between runs, which is the same idea as a local Docker
layer cache, just shared through GitHub's cache backend.

## Phase 2: Monitoring and incident drills

<!-- entries appended as obs tasks finish -->

## Phase 3: Infrastructure as code

<!-- entries appended as infra tasks finish -->
