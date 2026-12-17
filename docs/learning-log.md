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

## App lane: the read path (10 Dec 2026)

**Bug story: two broken endpoints and no test to notice.**
**Symptom:** `GET /api/v1/accounts/{n}/balance` and `.../transactions` returned
500 with `InvalidDataAccessApiUsageException: Query requires transaction be in
progress`. `GET .../transactions` also never contained any transactions.
**Cause:** `AccountController` called `findByAccountNumberForUpdate()`, which
carries `@Lock(PESSIMISTIC_WRITE)`, with no transaction around it —
`spring.jpa.open-in-view=false`, so there is no implicit transaction on the
request thread. The lock was wrong for a read anyway: it would have made every
balance check queue behind every transfer on the same row. Separately, the
entity never mapped `created_at`, and no repository method selected history, so
the "history" endpoint could only echo the balance.
**Fix:** reads use `findById()`; the pessimistic lock stays in `TransferService`,
where money actually moves. `TransactionRepository.findHistory` returns both
directions (`from_account = x OR to_account = x`) newest first, and
`ApiExceptionHandler` maps `AccountNotFoundException` to 404 — it previously had
no handler, so an unknown account was a 500 instead of a 404.
**Lesson:** the unit tests mocked the repository, so a controller wired to the
wrong query method passed every one of them. The new
`PaymentApiIntegrationTest` boots the real Spring context against a real
PostgreSQL container and calls the endpoints over HTTP — exactly the requests
that were failing.

**Bug story: Testcontainers could not talk to Docker, twice.**
**Symptom 1:** `Could not find a valid Docker environment`. The strategy log
named it: `client version 1.32 is too old. Minimum supported API version is
1.40` (Colima runs Docker 29) and `NoSuchFileException (/var/run/docker.sock)`
because the socket is at `~/.colima/default/docker.sock`, which the `docker`
CLI finds through its context but the Java client does not.
**Fix 1:** `DOCKER_HOST` for the shell, and `src/test/resources/docker-java.properties`
with `api.version=1.40` — docker-java reads that file from the classpath root
and lets system properties override it. API 1.40 is accepted by every Docker
from 18.09 to 29.x, so GitHub-hosted runners are unaffected.
**Symptom 2:** `error while creating mount source path
'/Users/macbook/.colima/default/docker.sock': mkdir ... operation not
supported`. Testcontainers' `ryuk` cleanup container bind-mounts the Docker
socket, and the bind source is resolved **inside the daemon's filesystem** —
which for Colima is a VM. The path exists on the shared home mount, but that
mount cannot serve socket files, so the daemon tried to `mkdir` it instead.
Regular files mounted fine; only sockets failed.
**Fix 2:** `TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/run/docker.sock`, set through
surefire's `environmentVariables` so nobody has to remember it. `/run/docker.sock`
is dockerd's own socket inside the VM, and on Linux `/var/run` is a symlink to
`/run`, so the same path exists on GitHub-hosted runners. Testcontainers still
presents it to ryuk at `/var/run/docker.sock` inside the container.

**Q: Why is a balance read not allowed to take a `PESSIMISTIC_WRITE` lock?**
**A:** A lock is a shared resource: while one transaction holds it, every other
transaction touching that row waits. Transfers need that — two accounts, two
locks, no lost updates — but a read-only balance check would then block behind
transfers and behind other reads for no benefit, and here it did not even have a
transaction to hold the lock in, so the query failed outright. Locks belong to
the write path, in `TransferService`, where the invariant "balances never go
negative" is actually enforced.

**Q: What is the difference between a unit test and an integration test, and why
did this repo need both?**
**A:** The Mockito unit tests replace the repository with a fake, so they verify
the service's logic quickly and without infrastructure — but they cannot detect
that the controller asked the repository for a query that needs a transaction.
The integration test starts the real Spring context against a real PostgreSQL
container and calls the HTTP endpoints, which is how it caught the 500s. Unit
tests answer "is the logic right", integration tests answer "does the wiring
work"; this bug was pure wiring.

**Q: Why does an unknown account have to be 404 and not 500?**
**A:** 500 means the server broke; 404 means the client asked for something that
is not there. A caller (or an API gateway, or a load balancer) retries on 5xx and
gives up on 4xx, so returning 500 for a mistyped account number turns a client
mistake into an incident-shaped signal — and it hides real 500s behind noise.

### The double spend (found by testing the running app, 10 Dec 2026)

**Bug story: history said one transfer, the balance said two.**
**Symptom:** posting the same `reference` twice returned `201 COMPLETED` both
times. `KHQR-0001` went 482.50 → 479.50: two debits of 1.00 for what should have
been one transfer, while the `transaction` table held a single row — its
`reference` column is the primary key, so a second row was impossible.
**Cause:** `Transaction` has `@Id` but no `@Version`. Spring Data's `save()`
decides whether an entity is new by looking for a version property first and
falling back to the id — with no version, a non-null id means "already
persisted", so `save()` issued a **merge**: a `SELECT` followed by an `UPDATE`
of the row that already existed. An UPDATE cannot violate a primary key, so the
database never objected, the debit committed, and the audit row was quietly
rewritten instead of duplicated. The money moved; the evidence did not.
**Fix:** two layers. `existsById(reference)` runs before any lock or balance
change and throws `DuplicateReferenceException` (409), which covers the normal
case — a retry, a copied request. The audit row is written with
`EntityManager.persist()` instead of `save()`, which always INSERTs, so a
concurrent duplicate that slips past the check hits the primary key, throws
`DataIntegrityViolationException`, rolls the whole transfer back and is mapped
to 409 as well. No money moves without a row, and no row exists without money
moving.
**Lesson:** "the database has a primary key" is not a guarantee if the ORM
chooses `UPDATE`. The constraint only protects the code paths that actually
exercise it — and the unit tests could not see this either, because they mocked
the repository.

**Bug story: every business rejection was a 500.**
**Symptom:** overdraft, zero amount, negative amount, missing reference, missing
accounts — all `500 Internal Server Error`.
**Cause:** `TransferValidationException` and `InsufficientFundsException` both
extend `RuntimeException` and had no `@ExceptionHandler`, so Spring fell through
to its default error handling. The server was reporting itself as broken for
perfectly normal "no" answers.
**Fix:** `TransferValidationException` → 400 (the input is wrong),
`InsufficientFundsException` and `DuplicateReferenceException` → 409 (the input
is fine but conflicts with state the caller does not control), plus a
`DataIntegrityViolationException` backstop → 409.
**Lesson:** a payments API's error contract is part of its design. 400, 404 and
409 tell a caller to fix the request, look it up, or try later; 500 tells
everyone to wake up.

**Lesson from a false alarm:** one test batch, run while `helm upgrade` was
mid-rollout, returned a bare `400 Bad Request` for every single request —
including ones that had worked seconds earlier. The same batch a minute later,
after the rollout finished, was all green. The mechanism was never pinned down
(probably traefik re-resolving endpoints while the Service churned), but the
habit it taught is permanent: **re-run a batch of failures before treating them
as findings, and do not test during a deploy.**

**Bug story: the landing page failed because of a semicolon in the CSS.**
**Symptom:** `GET /` returned a bare `400 Bad Request` with the body
`Conversion = ';'` — for every client, every `Accept` header.
**Cause:** the page's HTML was assembled with `String.formatted()`. The CSS
contains `width: 100%;`, and `formatted()` parses `%` followed by `;` as a
format conversion specifier, so Java threw
`UnknownFormatConversionException("Conversion = ';'")`. My own
`IllegalArgumentException` handler then dutifully turned it into a 400 — the
error mapping was correct, the error was mine.
**Fix:** no format string at all: the HTML keeps a `{{ROWS}}` placeholder and
the controller substitutes the rows with `replace()`. A placeholder has no
syntax to misparse.
**Lesson:** `.formatted()` / `String.format` is a *parser*, and it parses the
whole string — CSS, HTML entities, percent signs and all. When only one piece
varies, substitute the piece, not the document. The integration test
(`GET /` → 200, `text/html`, both account numbers present) is what caught it;
the unit tests could not, because no unit test had ever rendered the page.

**Q: Why does `GET /` return 406 to a client that asks for JSON?**
**A:** The mapping declares `produces = text/html`, so a client sending only
`Accept: application/json` gets `406 Not Acceptable` — the resource exists but
cannot be represented in the format the client will accept. That is correct
behaviour for a browser page served by an API: it tells an API client to stop
asking the HTML route for JSON instead of handing it a page it cannot parse.

**Q: Why is `reference` the primary key of the audit table?**
**A:** It is the identifier the client already has, so it makes a transfer
traceable end to end and turns "did this go through?" into a lookup instead of a
guess. The cost is that it must be unique — which is exactly why reusing one has
to fail loudly rather than be merged into the row that is already there.

**Q: What is idempotency, and is this endpoint idempotent?**
**A:** An operation is idempotent if doing it twice has the same effect as doing
it once. A payment API needs this because clients retry after timeouts and
cannot know whether the first attempt landed. This endpoint is now *safe to
retry* — the second attempt returns 409 and moves nothing — but strictly it is
not idempotent, because a retry of a completed transfer returns a conflict
rather than the original result. Returning the original `201` for a repeated
reference is the usual next step, and it needs the audit row to carry the
response, not just the money movement.

## Phase 2: Monitoring and incident drills

**Q: What is the difference between a memory request and a memory limit?**
**A:** The *request* is what the scheduler reserves when placing the pod — it
guarantees the node has room. The *limit* is the hard cgroup ceiling: the
kernel's OOM killer SIGKILLs the container the moment usage touches it. Drill 2
set the limit (256Mi) below the app's measured steady state (peak 352.6 MiB),
so the kill was deterministic. Requests and limits can differ; requests alone
never stop a container from dying.

**Q: The Alertmanager logs showed no notification lines — how did you prove the Telegram alerts were delivered?**
**A:** From metrics, not logs: `alertmanager_notifications_total{integration=
"telegram"}` counts successful dispatches and
`alertmanager_notifications_failed_total` counts failures by reason. It read
8 sent / 0 failed while the default `info` log level hid every notify line —
counters are emitted regardless of log level, so they are the more reliable
evidence. The lesson generalises: when a log is suspiciously empty, check
whether the log level even allows the line before concluding nothing happened.

**Q: Why did restoring the memory limit reuse the old ReplicaSet instead of creating a new pod?**
**A:** A ReplicaSet is selected by `pod-template-hash`, a hash of the pod
template. The restore patch made the template byte-identical to the original
one, so Kubernetes matched the existing ReplicaSet and simply kept its pod —
the crashlooping surge pod was scaled away. Reverting a change exactly is
therefore cheaper than applying a "new" change: no extra pod, no extra pull,
and the rollout completes as soon as the bad surge pod terminates.

**Q: Why did the balance endpoint hang for 30 seconds instead of returning an error immediately?**
**A:** The request thread calls HikariCP's `getConnection()`, which blocks for
up to `connectionTimeout` (30 s by default) waiting for a free or creatable
connection before it throws. With postgres gone every request paid the full
wait — the 11 Dec logs show the first WARN at 11:49:29 and the first
`Connection is not available, request timed out` at 11:49:59, exactly 30
seconds later. This is called a *slow failure*: it is worse than a fast error
because it occupies Tomcat threads and makes clients time out instead of
retrying quickly.

**Q: The pod was Ready the whole time the database was down. Is that a bug?**
**A:** It is a configuration gap. The readiness probe hit
`/actuator/health/readiness`, which only reflects Spring's `readinessState`
(startup/shutdown) and knows nothing about the datasource, so kubelet kept the
pod in the Service endpoints and the ingress kept routing to an app that could
not answer. Including the datasource in the readiness group
(`management.endpoint.health.group.readiness.include`) would have removed the
pod from rotation within seconds and turned 30-second hangs into immediate
502s — the classic trade: a readiness check that is too strict causes
restarts, too loose causes slow failures.

**Q: Why did `PostgresDown` fire in 70 seconds while the app's own error-rate
alert only fired after the outage was over?**
**A:** `PostgresDown` reads `kube_pod_status_ready` from kube-state-metrics —
the kubelet's view of the postgres pod, which goes false the moment the pod is
deleted, regardless of what the app thinks. The error-rate alert reads
`http_server_requests_seconds_count`, and those counters only advance when a
request *completes*; hung requests are invisible until they time out ~30 s
later and finish with a 500. Infrastructure signals gave the early warning,
application signals confirmed the damage retroactively — you need both layers.

**Q: What does `helm rollback` do to the release history — can you get back to the broken state?**
**A:** Rollback does not delete anything; it applies the target revision's
stored manifest as a *new* revision. This drill's history reads 13 `deployed`
→ 14 `failed` → 15 `deployed` ("Rollback to 13"), so every step including the
broken one stays on record — which is what an auditor (or an interview
examiner) wants: you can prove what shipped, what failed and what restored
service. Getting *back* to the broken state is just another rollback to 14.

**Q: Why did the pipeline go red while every user request returned 200?**
**A:** Because `helm upgrade --wait` couples job success to *rollout* success,
not to "the manifest was applied". The bad pod was applied fine but never
became Ready (it could not start a server), so `--wait` timed out after 5
minutes and exited non-zero. Meanwhile the Service only routes to Ready
endpoints and the old pod was still Ready — so users were unaffected while
the gate correctly failed. Without `--wait` the same deploy would have been a
green job and a silently broken cluster; the flag is load-bearing.

**Q: The drill ended with a rollback — what would you have done if the
rollback had not fixed it?**
**A:** Rollback restores configuration, so if it had not fixed the app the
cause would not have been configuration — I would verify the restored revision
actually rendered the old values (`helm get manifest payment-api -n
payments-staging | grep DB_HOST`), then check the layer the rollback cannot
touch: image content (bad tag pushed under an old version), the Secret
(password rotated), or the database itself. The decision point is comparing
`helm history` (what we asked for) against the pod's actual spec and logs
(what we got): if they match and it still fails, roll forward with a new
release that fixes it instead of rolling back again.

## Phase 3: Infrastructure as code

**Q: Why is Terraform state stored locally instead of in an S3 bucket, which
is the usual production advice?**
**A:** Because of how AWS Academy Learner Lab works: it issues new temporary
credentials every session, and an S3 backend needs stable credentials to
authenticate on every `plan`/`apply` — so the backend would break the moment
you log in again. Local state is also gitignored (`.gitignore` in
`infra/terraform/`), so nothing sensitive can be committed by accident. The
real-world lesson is that "always use remote state" assumes stable
credentials and a team; when that assumption is false, local state is the
correct engineering choice — you move to S3 + DynamoDB locking when you get a
long-lived account and more than one person applying.

**Q: You configured two firewalls — the AWS Security Group and UFW on the
server. Isn't that redundant?**
**A:** They are redundant on purpose, because they fail in different ways. The
Security Group is enforced by AWS *outside* the machine: it survives an OS
compromise, needs no agent, and can only be changed through the AWS API with
your credentials. UFW runs *inside* the host and protects against threats the
perimeter cannot see — for example a process already on the box probing
internal ports, or a rule accidentally opened in the cloud layer. In this lab
the Security Group exposes 22/80/443 only (6443 is deliberately closed so
kubectl must go over an SSH tunnel), while UFW additionally scopes the
node_exporter port (9100) to the pod CIDR 10.42.0.0/16 — a granularity the
Security Group cannot express. The interview answer: defence in depth means
each layer must be able to catch what the other one misses.

**Q: Your restore test compares row counts. Is that enough to call a backup
"valid"?**
**A:** It is a necessary first check, not a complete one. It proves the dump
is structurally sound (gzip integrity, statements parse with
`ON_ERROR_STOP=1`) and that the data landed — but row counts can match while
individual values are wrong or stale. A stronger test, in order: compare a
checksum of a specific table (`pg_dump --data-only` vs `md5` of a `SELECT`),
run the application's own read path against the restored database (the
balance endpoint returning 200 from restored data), and restore a *timed*
backup to measure RPO. What matters for the interview is the principle: a
backup is a hypothesis until it has been restored — `scripts/restore-test.sh`
exists because `pg_dump` exiting 0 only means the dump *ran*, not that you can
get your data back.

**Q: Why disable Traefik when installing k3s? Doesn't k3s already give you an
ingress?**
**A:** k3s ships Traefik pre-installed and bound to host ports 80/443, which
is exactly where this project's Nginx needs to listen for the TLS termination
step. Two ingress controllers fighting over the same ports means one of them
crash-loops or, worse, silently answers half the traffic with the wrong
backend. The plan required Nginx with TLS (a skill already demonstrated by
hand in the AWS Academy labs), so `--disable traefik` hands port ownership to
Nginx, which proxies to the app's stable NodePort (30080). The general rule:
decide who owns the ingress *before* installing, not after the port conflict
appears in `kubectl get pods -A`.

---

## 17 Dec: six pipelines cancelled because a self-hosted runner died quietly

**Symptom:** every push to `main` between 11 and 14 Dec produced a workflow
where build/test/sonar/trivy/push all went green, then `deploy-staging` sat
"waiting for a runner" until GitHub cancelled the whole run after 24 hours.
Six runs in a row, same shape — `gh run list` showed `completed / cancelled`,
not `failure`, which made it look like GitHub's problem rather than ours.

**Cause:** the self-hosted runner process on this laptop was killed on
11 Dec (`runner.log` ends with `Exiting with unknown error code: 143` — SIGTERM)
and nothing restarted it. The k3d cluster had also died with the machine
(`k3d cluster list` → `0/1` servers, containers `Exited (137)`). A
GitHub-hosted runner cannot take over those jobs by design: they run on
`runs-on: self-hosted` because the cluster sits behind the laptop's NAT. So
the jobs had nowhere to run, and a queued self-hosted job is not an error —
it just waits until the 24-hour cancellation deadline.

**Fix:** `k3d cluster start bank-lab` (all pods returned, readiness `UP`),
`./run.sh` in `.github-runner/` (log: `Listening for Jobs`), then
`gh run rerun <id> --failed` on the last cancelled run. All six jobs green,
`deploy-staging` finished in 45s, and the staging pod came up on image
`5ce28e4` — the exact tag the cancelled run had failed to deploy days
earlier.

**Q: Why did the pipeline show `cancelled` instead of `failed` when the
runner was dead?**
**A:** `failed` means a job ran and its steps returned non-zero. Nothing ran
here — the job was assigned to a runner that never picked it up, so after 24
hours GitHub cancelled the run and reported `cancelled`. That distinction is
what made the outage easy to miss: a red X invites investigation, a grey
cancel looks like someone (or some timeout) chose to stop it. In an interview
this is the "monitor your own pipeline" lesson: a deploy job that never
finishes is as broken as one that errors, and the runner's `status=offline`
in `gh api .../actions/runners` was the one signal that named the cause
immediately.

**Q: Why use a self-hosted runner at all if GitHub-hosted ones are more
reliable?**
**A:** Only the two deploy jobs need it. Build, test, Sonar and Trivy need
nothing but Docker and a JDK, so they stay on GitHub-hosted runners where
there is nothing to babysit. The deploy jobs must reach a k3s cluster running
in Colima on this laptop, behind NAT — an address GitHub's runners cannot
route to. So the trade was deliberate: accept the operational burden of a
runner we own (and its failure mode above) in exchange for the cluster
staying local and free. The mitigation we do not yet have: nothing restarts
the runner after a reboot, which is the next item on the board.

**Q: `k3d cluster start` brought the whole monitoring stack back — is that
recovery, or luck?**
**A:** Recovery, because everything that matters was declared as code: pods
came back from their Deployments, the Prometheus PVC still held the alert
history, and the app's readiness returned `UP` without anyone re-deploying.
The only manual steps were starting two processes (cluster and runner) that
have no auto-start yet. That gap is exactly what the infra lane's Phase 3
work exists to close — a LaunchAgent for the runner and a documented
runbook for the cluster turn "I restarted four things and hoped" into a
procedure.
