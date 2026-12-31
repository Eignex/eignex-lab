# Nomad execution

Nomad is the only experiment executor: ordinary submissions and schedules run as Nomad batch jobs on
the native Mac client and on Linux Spot workers; analysis and rechecks stay in the local maintenance runner. The
sandbox commands below create an isolated test cluster; managed services and automatic admission follow later.

The coordinator refreshes capacity independently every five seconds, so source checks and worker reconciliation
cannot delay the 30-second freshness gate. Node details are cached by Nomad's `ModifyIndex`; node changes invalidate
the cache. The capacity adapter also publishes inventory independently of pool renewals. Renewal failures identify the
pool and error code without logging signed grants or response bodies.

An independent out-of-process watchdog (`deploy/lab-watchdog.sh`, run every minute by `com.eignex.lab.watchdog` on the
Mac and also invoked from `deploy/host-maintenance.sh`) monitors per-loop coordinator heartbeats
(`$LAB_DATA/nomad/coordinator-heartbeats.json`), unacknowledged intents in `execution_outbox`, end-to-end queue
starvation against Nomad's ready nodes, and stale `down`/`disconnected` or zombie `ready`/`ineligible` cloud Nomad nodes.
It purges stale Nomad nodes with no `DesiredStatus=run` allocations, re-enables zombie `ready`/`ineligible` cloud nodes
that reconnected after a completed client shutdown drain, nudges a wedged autoscaler when cloud nodes stay idle with no
active jobs or leases, and on a coordinator stall captures
a `jstack` dump to `$LAB_DATA/logs/` before restarting only `nomad-coordinator` on the current release (never rolling
back and never restarting Nomad agents or the process supervisor). Both the loop heartbeats and the watchdog report
(`$LAB_DATA/maintenance/watchdog.json`) are surfaced on `/health`.

Every five minutes, the coordinator asks Nomad to garbage collect this lab's native allocations that have been
`complete` or `failed` for at least one hour. This removes disposable allocation workspaces and task logs, while
accepted results, job files, shared corpus and build caches remain in their own stores. Active, unknown, recent,
unrelated and unreachable allocations are skipped. Cleanup uses Nomad's client allocation GC API, which also
refuses active allocations, and does not restart the native agent or its workers. Nomad's normal disk-pressure
cleanup remains enabled; its default thresholds alone can retain several large finished workspaces.

The reusable Kotlin pieces are `ResourceBudget`, `NomadCpuCapacity`, and `NomadBatchJob`. The operator-only command
`eignex-lab nomad-spec <session.json>` validates a session and prints native Nomad Job JSON. It does not submit it.
Linux uses Docker with hard CPU/memory limits; Mac uses native `raw_exec`, explicitly marked as advisory scheduling.
CPU conversion uses the pinned driver's `cpu.usablecompute` denominator, not total MHz, to account for host reserves.
Live verification checks that the resulting cgroup quota never exceeds the declared vCPU budget.
Generated jobs require that exact CPU fingerprint as well as the requested node class, preventing a job converted
for one pool from being placed on a node with a different quota denominator.

## Linux verification

Requires Docker, curl, jq, unzip and JDK 25. The sandbox downloads checksum-pinned Nomad into the ignored build directory.
It runs a normal persistent single-server agent with mutual TLS and ACLs, bound to loopback ports 14646–14648.
The Linux client runs in a privileged Docker container with the local Docker socket and host cgroups mounted;
this is a local/CI prototype, not the cloud bootstrap configuration. It uses its own node class and data directory.

```sh
./gradlew :lab-app:test --tests com.eignex.lab.NomadBatchJobTest installDist
export JAVA_HOME="$(./gradlew -q :lab-app:printJavaHome)"
bash deploy/nomad/sandbox.sh install
bash deploy/nomad/sandbox.sh start
bash deploy/nomad/sandbox.sh verify
bash deploy/nomad/sandbox.sh stop
```

`verify` submits two 0.5-vCPU sessions and a 0.25-vCPU build stand-in to the same node. Each starts three CPU-bound
children in detached process sessions. It checks overlapping execution, cgroup quotas, throttling, memory ceilings,
and measured aggregate CPU use. It also submits a memory-exhaustion task and cancels a task with detached children.
These are synthetic execution probes, not real solver builds or JFR measurements. Results go to
`build/nomad-prototype/verification.json`; all probe jobs are deregistered, including on failure.

The base and probe images are pinned in `versions.json`, along with Nomad 2.0.7 and Autoscaler 0.6.0. The sandbox
does not run the Autoscaler. The agent image adds only the utilities Nomad needs for node fingerprinting. Node CPU and memory are otherwise detected normally; the prototype reserves 500 MHz and 256 MiB
for its host. It does not request whole-node exclusivity.

Use `sandbox.sh cli node status` or `sandbox.sh cli job status <id>` to inspect the isolated cluster. The script
passes its own TLS configuration and ACL token rather than inheriting a production `NOMAD_*` environment. Tokens
and private keys remain under the private, ignored state directory; upload only verification reports to CI.
`stop` retains state for restart. Choose another `--state` directory and nonoverlapping `--port` range for another
prototype; pass these options before the action. Existing state cannot be transferred between ports casually.

## Native Mac check

On the Mac, use the same build/install/start steps, then:

```sh
bash deploy/nomad/sandbox.sh native-probe
bash deploy/nomad/sandbox.sh stop
```

The Mac starts the native Nomad agent as the current user, with the same loopback TLS/ACL configuration and no Linux
VM. The probe runs native bash processes and saves `native-verification.json`. Its CPU/memory settings are
scheduling budgets, not hard quotas. Native execution still needs the host's usual tooling and permissions.

## Render a session

Save an operator-owned JSON input with the target pool's actual fingerprinted usable MHz and total logical CPUs:

```json
{
  "id": "lab-probe-example",
  "platform": "linux",
  "nodeClass": "lab-prototype-linux",
  "cpuCapacity": {"usableMHz": 43900, "logicalCpus": 20},
  "budget": {"cpuMillis": 500, "memoryMiB": 256, "parallel": 1},
  "image": "ubuntu@sha256:008173c23f95b170204355c12626cb5a965d779a7e1283b09e9cffbb1bf33ca3",
  "command": ["bash", "-c", "echo bounded session"]
}
```

```sh
lab-app/build/install/eignex-lab/bin/eignex-lab nomad-spec session.json > job.json
bash deploy/nomad/sandbox.sh cli job run -json job.json
```

For `platform: "mac"`, omit `image`, use `nodeClass: "lab-prototype-mac"`, and provide a native executable and args.
This is an operator tool, not an endpoint for arbitrary commands; real workers receive versioned work manifests
from the coordinator.

## Portable worker and native supervisor

`WorkManifest` version 1 carries planned arms, full commits, cases, resource budgets and checksum-declared build
bundles. The executor renders the existing solve/reference/profile commands after staging on its own host.
Archives are bounded, locked, verified and atomically published; each attempt receives a private copy before any
measurement launcher is installed. Bundle OS/architecture/toolchain identities prevent accidental cache mixing.
Reference model/data/include paths in a manifest are relative to its bundle, never coordinator filesystem paths.

Run `eignex-lab process-supervisor --socket /private/path/process.sock` as a separate same-user service on the
Mac, from an immutable release (`supervisorLauncher` in the native-services settings). The socket and ownership
registry are private. It must live outside the Nomad client and worker services. Each connection owns a process
tree; connection loss, lease expiry and timeout stop it. An inherited random marker finds children that create new
sessions and are reparented; PID/start identity is rechecked before signals. A service restart cleans recorded owners
before accepting new work. This assumes trusted lab programs preserve their inherited marker; it is not a sandbox for
hostile executables. Linux uses the same supervision protocol inside its allocation, with the Docker cgroup as the
final cleanup/enforcement boundary. The supervisor is a small JVM (48 MiB heap, serial GC, C1 only); every command
starts under a few lines of `/usr/bin/perl` that call setsid, set umask 077 and report a signal apart from an exit
code, which Java cannot do itself.

The offline acceptance command is `eignex-lab worker-local manifest.json ROOT SOCKET LAB_LAUNCHER`. Put the approved
ZIP inputs at `ROOT/inputs/<sha256>.zip`. It runs complete paired iterations without opening SQLite or loading
provider configuration and writes `ROOT/results.json`. Its bounded 70-second offline lease is for acceptance probes;
connected workers use coordinator renewals.

Build a portable worker image with `./gradlew installDist` and
`docker build -f deploy/nomad/worker.Dockerfile --build-arg WORKER_RELEASE=$(git rev-parse HEAD) -t REGISTRY/lab-worker:RELEASE .`.
Record the resulting registry digest in pool configuration. The image starts from the pinned multi-architecture
toolchain base (`worker-base.Dockerfile`, published by the `worker-base` workflow), shared across providers and
releases; no cloud CLI, provider credential or database is included. The image entrypoint starts its allocation's
supervisor before invoking the requested worker command.

Image construction sets the executable modes of the entrypoint and the JVM launcher, which also runs the supervisor,
explicitly. Before publishing or activating a digest, run `timeout 30s docker run --rm --network none IMAGE --smoke-test` (on macOS,
use an equivalent 30-second process timeout). This starts the actual entrypoint and supervisor and invokes the
packaged JVM launcher offline. Image publishing, host-image baking and the connected CI probe enforce this gate.
The coordinator ACL needs `read-logs` to retain up to 8 KiB of startup stderr. A missing or collected log remains
`unavailable`; executable driver errors are retained even when no process starts. Ordinary `job.log` diagnostics
identify the allocation, entrypoint or native launcher, image and release, with known worker credentials redacted.
Three proven exit-126/127 or executable driver failures for the same runtime before registration stop automatic
replacement across coordinator restarts. Manual retry starts a fresh budget; prior sessions, costs and accepted
case rows remain retained. Image-pull failures, OOM, eviction and node loss keep their infrastructure recovery policy.

The worker includes MiniZinc and its bundled reference solvers from a pinned multi-architecture distribution.
The coordinator separately needs a MiniZinc distribution with the external Gecode backend on its service
`PATH` (or set `LAB_MINIZINC` to the MiniZinc executable). Only the
[MiniZinc completion checker](../../docs/source-checking.md#minizinc-completions) may search, and only for a
satisfying extension of fixed model outputs at the recorded objective. Other checkers evaluate supplied
assignments or proofs without search. No checker reruns an optimization problem.

## Connected coordinator and worker protocol

Run `eignex-lab nomad-coordinator /private/path/coordinator.json` with the ordinary `LAB_DATA`, `LAB_JOBS` and
`LAB_CORPUS` configuration. Copy `coordinator.example.json` and replace its paths. Nomad control uses a narrowly
scoped ACL token and mTLS with PKCS12 client/trust stores; password and key files must be private. Apply
`coordinator-policy.hcl` in the matching namespace. Workers receive neither these files nor database access.
The worker listener defaults to loopback, separately from the operator API. A non-loopback listener requires
`privateNetwork=true` and an authenticated encrypted private route, or an HTTPS proxy terminating on loopback.
HTTP workers outside loopback must explicitly set `LAB_WORKER_PRIVATE_TRANSPORT=true` for that private route.

Session admission is automatic once queue settings are configured. `NomadBackend.enqueue` validates the manifest
against the stored experiment, arm commits and case plan, then persists the session, credential hash, manifest and
Nomad submission intent together. Native/cloud preparation and normal queue admission use this protocol.

Every `/worker/v1/sessions/<id>/` request carries its scoped session token, allocation ID and a signed Nomad workload
identity. Named identities have audience `eignex-lab-worker` and a ten-minute lifetime. Their renewable file lives at
`local/lab-worker.jwt` in the private allocation; restrict Nomad filesystem/job read permissions as credential access.
The worker reloads it on every request. Only the configured Nomad cluster supplies verification keys. The server
checks signature, expiry, audience, namespace, job, task and allocation, then checks durable generation/lease ownership.
A copied old allocation token cannot authenticate as its replacement.

The protocol registers a release, claims complete iterations, renews leases, publishes preparation/execution/upload
phases and case starts, uploads checksum-addressed outputs, and commits the full iteration manifest. CPU permits
bound aggregate case threads; durable claim grants preserve the experiment's per-node parallel cap across sessions.
Workers renew every ten seconds and stop owned processes ten seconds before their last confirmed lease would expire,
using monotonic local time. A volume hold blocks registration, new claims and acceptance; existing workers can still
renew leases and report progress, and stop intents remain available. Pause drains at the iteration boundary.
Cancellation fences ownership before stop delivery.
The coordinator probes volume health on a dedicated five-second monitor. Control requests read its cached sample;
an unavailable or more than fifteen-second-old sample holds growth without blocking lease renewals. Artifact and job
file writes still validate the mounted volumes and free space on their I/O workers. Separate bounded I/O dispatchers
keep uploads, checksum verification and filesystem sync off Netty call threads and away from capacity and heartbeat work.
Source publication remains serial to protect Git mirrors, but admission polls it in the background. Preparation plan
publication, accepted result copies and diagnostic log writes also run on bounded workers, so one slow disk operation
does not stop other prepared experiments from being admitted or worker sessions from being reconciled.
Deletion waits until every session's durable stop has been acknowledged. An explicit `lab retry` preserves previous
loss events; infrastructure recovery requires no manual retry and has no experiment retry allowance. The coordinator's
configured namespace scopes both job submission and signed allocation identity verification. Admission enforces stored host placement
and the existing local-only exceptions, including reference runs and local schedules.

Profiles with `runTimeoutSec` use the experiment's durable accumulated active time. Lease responses carry the
remaining whole-run allowance; workers track it monotonically across preparation, builds, execution and transfers.
Supervision reserves shutdown and cleanup time inside that allowance. Expiry permanently fails and fences the run
as a workload timeout. Accepted timeout captures still ingest after failure. Ordinary case
timeouts retain the existing 30-second shutdown grace for JVM/JFR output.

Uploads resume from the confirmed byte offset and publish only after size/checksum verification and filesystem sync.
Small inline results (at most 1 MiB and 128 distinct blobs per request) first sync one packed batch into
`LAB_DATA/nomad/result-journal` on the coordinator's internal SSD. Acceptance still validates ownership, checksums
and the durable database commit. Reads and result projection can use pending batches immediately. Two background
workers copy them to the external artifact store; a batch is reclaimed only after every external blob is durable.
The journal reserves rounded file blocks and metadata within a fixed 128 MiB budget, also enforces the internal
free-space guard, and returns retryable backpressure when full. It never evicts pending accepted data. Captures up to
64 MiB and 128 distinct blobs use `/commit-packed`: one length-prefixed JSON manifest followed by raw checksum-addressed blobs.
The receiver reserves its complete worst-case disk charge before streaming, hashes each blob, and syncs the completed
pack before acceptance. Slow senders have separate I/O slots and never hold the small-result journal lock. Retries reuse
pending blobs. Larger iterations stream `/uploads-packed` batches, each bounded to 64 MiB and 128 distinct blobs, then
send one final commit for the complete iteration. A data-batch acknowledgement accepts no cases; the final commit still
checks the original attempt and complete paired rows. Artifact aliases retain all their names while transferring their
bytes once. Older coordinators return 404/405 and workers fall back to one resumable upload per distinct blob. Preparation
bundles and individual captures larger than 64 MiB continue directly to the external store. Keep `LAB_DATA` on the internal SSD; external artifact and job paths
can remain symlinks. Startup verifies and replays pending batches under an exclusive ownership lock. Before rolling
back to a coordinator without support for its pending pack sizes, stop acceptance and let all journal `.zip` files drain; preserve the
journal on a failed rollout rather than hiding acknowledged results behind an older binary.
`lab journal`, `/health.resultJournal` and the Nodes page expose reserved bytes, the 128 MiB limit, pending batches,
oldest batch age and drain failures. Reports are written atomically every five seconds and marked stale after fifteen.
The authenticated private `/capacity/journal` endpoint and `/capacity/metrics` read in-memory journal state without
touching the external volume. Reserved bytes include incoming streams and file/metadata overhead, even before a pack
is published. Error counters cover the current coordinator process; a retained failed batch keeps its error visible.

Cloud solve workers (a regional `LAB_SHARED_INPUT_URL` and no loopback signer) keep each distinct output of at least
`LAB_RESULT_BLOB_MIN_BYTES` (default 8 MiB, `off` disables; at most 5 GiB, one PUT) in the regional store under
`result-blobs/<sha256>` instead: the session signs one checksum-bound conditional PUT while the attempt holds its lease,
and the commit carries only the hash and size (`regionalBlobs`). Acceptance asks the store for each object's checksum
metadata and size and never trusts the declaration; an unreachable store is retryable, a missing or different object
(or a coordinator without the route) answers 422 and the worker sends every output to the coordinator instead. The coordinator copies such an output only when it first reads it — lazily on download for ordinary benchmark outputs,
or during result projection for profile captures — verifying its SHA-256 into the artifact store. File listings show
regional outputs with their declared size without asking the store; one the store's lifecycle has expired is noted in
the job's events when projected and reads as unavailable. Native workers are unchanged.

Workers retry connection failures and transient 429/500/502/503/504 responses for up to sixty seconds, bounded by their
remaining monotonic claim lease and whole-run allowance. Fencing, cancellation and run expiry stop immediately. This
allows a short coordinator restart without discarding completed work. Private workspace sealing hashes each file once
and records its inode/ctime receipt in the same pass. Warm reuse prunes generated files during that verification walk;
changed sealed files still force a fresh private copy. Repository manifests own build outputs; workers retain the complete approved inventory for every repository. `worker staging timing` separates inputs, workspace, setup,
sealing and the executing-phase notification so cold compilation is distinguishable from filesystem overhead.
Input downloads use bounded ranges and resume without rerunning captured cases. Accepted artifacts remain in the
artifact store (and pack into one sequential `archive.tar` with per-entry gzip for compressible blobs on archive)
without creating loose duplicate copies in `jobs/<id>/`, except per-case `.termination` markers, `Work.Profile`
captures and `Work.Script` outputs; source checks are recorded durably. A coordinator restart replays ingestion
and pending checks rather than resetting claims. Worker or allocation loss fences the old credentials and reruns only
unfinished iterations on another compatible node. Repeated infrastructure losses never exhaust an experiment or
discard accepted preparation/results. Recovery uses fresh sessions under the same concurrency, CPU/memory and capacity
limits, and waits when matching Spot capacity is unavailable. Loss events remain diagnostic history, not a job retry
allowance. Nomad task restarts remain disabled and its reschedule/disconnect policy is explicit.
Unregistered sessions that are paused or draining are fenced and stopped without waiting for an allocation
or worker exit. Registration and retirement serialize, so bound workers finish their owned paired rows;
retired pending reservations do not block replacement admission or retain autoscaling demand.
Ordinary solver exits/timeouts remain case outcomes. Linux workers refuse missing or mismatched runtime hard limits;
native workers report advisory enforcement. Resource counters are retained under each job's `nomad/` files.

The queue distinguishes preparation, waiting for compatible capacity, execution and final result checks without
rewriting the experiment's durable state. Registered clients that are down or ineligible are unavailable, and draining
clients cannot take new placements. These instances still consume the physical vCPU quota until the provider removes
them; replacements may grow only within that quota. Provider launch failures remain visible while Spot requests retry.
Unused startup requests are withdrawn when their work disappears, unless an unexpired manual capacity request keeps
them. Already ready, empty nodes retain the configured idle grace period.

`bash deploy/nomad/connected-probe.sh` builds the worker, uses a temporary loopback OCI registry to obtain a real
image digest, and runs the end-to-end acceptance test against a separate TLS/ACL Nomad sandbox. It exercises a paired
iteration, an API/coordinator restart, forced allocation loss, generation replacement, checksum ingestion and completion.
It stops its own agent and registry and retains private diagnostic state under `build/nomad-connected`. Never upload
that directory: it contains the sandbox CA, client keys, ACL token, allocation identities and session credentials.
Only test reports and non-secret verification summaries are CI artifacts.

## Managed native services and updates

`native-services.sh` manages four separate launchd daemons: the persistent Nomad server, native client, independent
process supervisor and lab coordinator. Copy the server/client/coordinator/native-services examples to private local
configuration, replacing every example path and `203.0.113.10` with the home address. The server listens for RPC on
all interfaces and advertises the home address so cloud clients reach it through the router; everything else stays on
loopback. Mutual TLS and ACLs guard the RPC port. The native daemon runs as the lab user.
Server and client state directories are distinct and persistent; both require TLS and ACLs. Keep all state and keys
private and back up the Nomad server snapshot alongside the lab database. Bootstrap its ACLs and issue the restricted
coordinator token separately; never give the management token to a worker.

On the Mac, `bash deploy/nomad/native-services.sh --init-runtime "$LAB_DATA/nomad"` (it needs jq) installs
the checksum-pinned native binary and initializes CA/server/client/CLI certificates. Set up the coordinator's PKCS12
stores from those CLI credentials and CA. Render without
registering anything using `--config native-services.json --output /temporary/review-directory`; review the plists,
then run `--config native-services.json --install`. Setting `LAB_NOMAD_NATIVE_CONFIG` in `lab.env` makes
`deploy/install.sh` (and its `LAB_INSTALL_DRY_RUN=1` dry run) run the same step.

When job files or the shared worker cache live on an external disk, grant macOS Full Disk Access to the lab's Java
executable (`javaHome`), which runs both the coordinator and the supervisor; inspect the `tccd` attribution if access
is still denied. Restart the drained supervisor after changing its runtime, and verify it can create an output file on the external
disk before enabling native scheduling. An HTTP 200 health response alone is insufficient: `held` must also be null.

A loopback client needs an explicit HTTP advertise address, as supplied in `client.example.json`; Nomad refuses
an implicit localhost advertisement at startup. Verify the client's actual CPU attributes before creating queue
templates. On the production Apple M4, Nomad 2.0.7 reported frequencies of 4 and 2 MHz and total compute of 28,
which underflowed `cpu.usablecompute` after the host reserve. Configure the documented
[`client.cpu_total_compute` override](https://developer.hashicorp.com/nomad/docs/configuration/client#cpu_total_compute)
with the host's reviewed scheduling calibration, then read the exported `cpu.usablecompute` and `cpu.numcores`
again. Pin those exact attributes in queue templates; native resource enforcement remains advisory.

The supervisor and maintenance runner share the same POSIX record lock (`LAB_NATIVE_EXECUTION_LOCK`, default
`$LAB_DATA/nomad/native.lock`). A native session reserves it across iteration boundaries and transfers. Several
experiments can share native execution within the coordinator's atomic aggregate CPU and memory budgets. The maintenance
runner still waits for the supervisor's collective reservation to end. The ownership marker survives supervisor death, so the maintenance runner cannot take the host before recovery has
cleaned recorded processes. Closing an experiment's last reservation cleans up only its processes. The collective lock is released when all experiments finish.
A missing or damaged supervisor holds native execution rather than granting unchecked ownership.

Native sessions drain for a pause or an update; priority orders admission without making an otherwise idle host exclusive.
On a Mac with two kinds of core, native solves together hold at most the performance cores (`LAB_CORES`), and native
preparations have a budget of their own, as many as the efficiency cores (`LAB_BUILD_CORES`; 0 makes them share `LAB_CORES`). macOS offers no way
to pin a process to a performance core, so the lab keeps at most that many busy and starts every native build under
`taskpolicy -c utility`: a build ranks below the cases, but
still takes some performance core time from them. `taskpolicy -b` would prevent that, at about a fifth of the build's speed. Memory remains one budget for both. A
release older than this split cannot read the placements it records: drain native sessions before rolling back past it.
A higher-priority job holds lower-priority native work off only while it needs the machine: it waits to prepare
natively (including while its cloud preparation is still unallocated), or its rows wait and its native solve sessions hold fewer than its vCPUs. Running at its full width (a
one-vCPU sweep or confirmation, say), it lets lower-priority work backfill the rest. While that job is a scheduled run
with a native session, backfill keeps the native reservation `nativeHeadroomCores` (queue settings, default 0) below
`LAB_CORES`; beside a confirmation, `confirmationHeadroomCores` (default 0). The largest headroom of the runs above a job applies. Backfilled
solves can narrow to fit down to 1.5 vCPUs. Preparation waits for its full budget. A session admitted before
the run started yields between rows until the total fits. Set either key only once a release that reads it is live: an older API, runner or
coordinator refuses unknown queue settings keys. The runner takes the lock
before updating or executing local work; remote Linux allocations continue. Ordinary updates restart only the
API/runner/coordinator. They leave the Nomad agents and supervisor running. Changing those services requires the
explicit `native-services.sh --install --restart-agents` maintenance option after draining native work. In-flight
workers use immutable release paths. Use the runtime pruner to remove releases after it checks their references.
Remove them only with `prune-runtime.sh` (see
[setup](../SETUP.md#runtime-pruning)), which keeps every release a process, service or job still uses. Keep server
snapshots and manifests needed for rollback.

## Provider-neutral capacity and operations

`capacity.example.json` defines homogeneous capability pools, purchasing market, explicit host memory reserves, finite
node/vCPU limits, sustained backlog, cooldown and idle retirement. Cloud profiles use Spot unless their tags explicitly request
on-demand, or an equivalent configured on-demand fallback handles a Spot shortage; measurements/builds do not reserve a whole node.
Every session budget includes its helpers. The policy packs free CPU and memory on ready nodes, accounts for booting
nodes, preserves per-experiment/per-host parallel caps, and reuses warm capacity for lower-priority eligible work.
Only old empty nodes contribute to voluntary scale-in: empty for a pool's `idleMs` (default 300000), or for its optional
`idleUnqueuedMs` (at most `idleMs`) while no active job could use the pool at all: every one is paused, cancelled,
held on prepared admission, already has no unclaimed rows, is local-only, or its tags, prepared requirements or market
rule the pool out. Unset, `idleMs` applies to the single warm spare; excess empty nodes beyond one warm spare retire
after at most 60 seconds (`CapacityPolicy.EXCESS_IDLE_MS`), still respecting billing-increment windows and warm/manual
floors. Terminating machines still consume quota until gone, without
restoring an obsolete provider target count. CPU budgets are logical vCPUs, separately from Nomad's MHz conversion.

Set the coordinator's optional `capacity` object to `{"settingsFile":"/private/capacity.json",
"inventoryFiles":["/private/gcp-inventory.json"],"healthTokenFile":"/private/capacity.token"}`.
The collector only publishes each pool's desired size; the Autoscaler applies it to the provider's group, and one that
runs without acting (it never retries a policy whose first provider call failed, as on a boot before the network is up)
leaves everything else healthy while no node is launched or removed. So the collector watches each pool's provider
target: a pool that wants more nodes than its provider targets for three minutes, or keeps real instances it no longer
wants for fifteen, is reported as a capacity failure (`lab capacity`, `lab placement`, `/nodes`), and with the optional
`"scalerRestartFile":"/private/autoscaler/restart"` in that object the collector creates the file, at most every ten
minutes, which makes the autoscaler's service restart it (`native-services.sh`'s `autoscaler`). A launch the provider
is still filling counts as applied, so a Spot shortage is never a stall.
Provider adapters write versioned `CapacityInventory` JSON atomically: observation time, pool IDs, instance IDs,
draining/target-count state and classified capacity failures. They contain no control credentials. The collector
joins this with live Nomad allocations; an unknown allocation conservatively consumes a whole node. It starts a growth
timer only for demand that cannot fit warm or booting workers, and persists backlog/cooldown/idle history across restarts.
Demand that only a booting worker covers keeps its pool's timer running until it is placed, so work arriving while that
worker boots grows the pool without a second sustained wait. One decision adds as many nodes as its backlog needs,
filling each before the next, within the pool's `maxNodes` and the vCPU quota; the cooldown runs from the previous
decision's growth. Within that cooldown, nodes a decision added that the provider's inventory does not list yet are held
as booting, so the next five-second decision does not withdraw them before the autoscaler (every ten seconds) and the
inventory (every ten seconds) have seen the new size; launches no remaining demand needs are still withdrawn.
A small sustained backlog can grow capacity without a core-hour estimate; `localFirstMs` and `sustainedMs` keep momentary
spikes from starting nodes. CPU packing uses all logical vCPU quota; Nomad's MHz conversion already incorporates its host
reserve. When pools span providers or regions with separate vCPU quotas, set optional top-level `quotaGroups`
(for example `{"gcp": 32, "hetzner": 64}`) and assign each bounded pool its `"quotaGroup"` key: every pool in a group
shares that per-provider ceiling, including booting, draining, unavailable and stale
provider instances. A settings file that still names the retired `localCores`, `localPressureHours`, `maxVcpus` or a pool's `reserveCpuMillis`,
`minLaunchVcpus` or `minLaunchAfterMs` is refused with the key and file to fix.

Set each pool's `hourlyUsd`, the price you expect one of its nodes to cost per hour, to send cloud work where it costs
least. Admission and node growth then rank compatible pools by what one case costs: the node's price times the larger of
the CPU and memory shares the session takes, over its cases. A cheap node with little memory therefore does not win work
it holds few cases of. Running nodes with room still come first and pools in a Spot shortage last, and equal costs fall
back to the larger node, then the name. The price ignores how fast the CPU is and is not read from the provider: update it
when Spot prices move. A market's pools must all have a price or none; without
prices the largest node wins, then the first name. A release that predates the key refuses the file, so deploy the
coordinator and API before setting it and remove it before rolling back.
Inventory and Nomad observations must remain within 30 seconds, including collection time. Missing/stale inventory,
unavailable local volumes or an expired monotonic sample return no growth authorization. Capacity collectors never
provision instances. Control credentials and purchasing-specific operations stay in provider adapters.

The private worker listener exposes read-only `/capacity/snapshot`, `/capacity/metrics` and a narrow instant query
endpoint at `/capacity/api/v1/query`. They require the separate capacity token, not a worker credential. The instant
endpoint implements only `lab_capacity_desired_nodes{pool="POOL"}` for the Autoscaler's Prometheus APM plugin and
`pass-through` strategy (`query_window="instant"`). It requires no Prometheus server and does not implement PromQL.
Use the text endpoint if an existing Prometheus deployment should collect it. Stale data produces an error, never
an old count that can authorize growth.

On the operator API, `/capacity/view` shows every allocation/experiment, its budgets, pool purchasing, desired counts,
unreserved CPU/memory and capacity failures. `lab capacity` shows its JSON; `lab execution ID` shows session/allocation
identities, phases and generations. Set `LAB_NOMAD_CAPACITY_SETTINGS` on the ordinary API to the same settings file,
then use `lab capacity request POOL NODES [TTL_SECONDS]`, `lab capacity leases`, or `lab capacity release LEASE_ID`.
Requests persist, remain within pool/vCPU limits and expire within one hour. During a Spot shortage an equivalent
configured on-demand fallback supplies the requested minimum; the original request and its expiry stay unchanged.
Worker credentials cannot create these requests. Existing wait/fetch/retry/cancel and accepted output paths remain.

### Unavailable Spot capacity

Set a Spot pool's `onDemandFallback` to a separate on-demand pool with the same vCPUs, memory/reserve and hardware tags,
at least its node limit, and an equivalent queue target (only node class and purchasing market differ). The GCP adapter
publishes zone exhaustion failures (`ZONE_RESOURCE_POOL_EXHAUSTED*`) with their timestamp and `UnfulfillableCapacity` code. A report is fresh for ten
minutes from that failure, then new admissions try that pool again. Quota, authentication, bootstrap and other errors
never change purchasing. A reclaimed instance is a shortage for the same ten minutes: the collector infers it when a
real instance of a Spot pool is terminating or gone although the pool did not want fewer nodes within the last three
minutes and the collector did not replace the instance for failing to start.

A fresh shortage first moves work to other Spot capacity. Admission ranks a short pool's target after the job's other
cloud targets, so new preparations and solves start on a compatible pool the provider can fill, and a job's solves
still waiting for a node of the short pool are given up (`placement-spot-alternative`) and placed there too, at most
once per job in ten minutes, including across coordinator restarts. Only the job's tags decide which pools are
compatible; a pending preparation stays where it is. `/capacity` lists the short pools as `spotShortages`.

On-demand is the last resort, because it costs several times Spot. A short pool buys its fallback once its work
has waited on the shortage for `onDemandAfterMs` (default 1200000, twenty minutes), or for `onDemandBacklogMs`
(default 300000) with at least `onDemandAfterJobs` (default 3) distinct jobs waiting. The wait runs only while the
pool stays short with sessions or a manual request waiting, and starts again after a coordinator restart; work that
left for another Spot pool no longer counts. Set `onDemandAfterMs` to 0 to buy on-demand as soon as a shortage is
reported. Already running workers finish on their current nodes, and explicit `spot` or
`!on-demand` selectors remain binding. Ready Spot capacity is reused before buying fallback capacity.

An unfinished preparation that has suffered two explicitly reported provider interruptions on the same pool
also moves its next replacement to that pool's configured on-demand fallback. This job-specific decision requires
a fresh healthy capacity snapshot and preserves the original budgets, inputs and all failed-attempt costs. It can
use on-demand even when Spot has free slots. Successful preparations, solve interruptions and unexplained worker
exits do not count. Bound workers keep their attempts; later solve placement remains automatic. Replacement
metadata records `repeated-preparation-interruption`, and a pending-session move records
`placement-preparation-interrupted`. Explicit Spot-only selectors still prevent this fallback.

The coordinator fences and replaces only unallocated sessions, retaining source commits, prepared inputs, budgets and
accepted paired rows. Replacement submissions record `lab_spot_fallback_from` and `lab_spot_fallback_reason`; execution
logs record `placement-spot-unavailable`, and `/capacity` and Nodes report active `spotFallbacks` and actual pool markets.
Fallback pools use normal idle retirement, leases and the same global vCPU limit.

Provision the on-demand counterparts before enabling the mapping, then install the updated capacity, queue and
adapter settings and render the Autoscaler policies with `autoscaler.sh`. Keep pinned worker runtimes unchanged.
Verify a bounded manual request reaches an on-demand node after an injected shortage in an isolated inventory, then
restore the real inventory, release the lease and verify idle retirement.
The `eignex-lab capacity-adapter gcp CONFIG` service skips renewal invocations when a fresh, verified zero-demand
grant and fresh provider inventory both show no instances or pending launches. Dormant fallback pools therefore do
not keep their capacity leases open. Active pools and unfilled launch targets still renew independently; a cached
shortage retains its original timestamp across adapter restarts.

Provider-side capacity expiry, bootstrap and live gates are in the [provider modules](../infra/README.md).

## Source builds inside worker budgets

A `WorkerBundle` may include a `build` recipe with explicit Gradle task paths and a bounded timeout. Builds run
through the independent supervisor before execution (an empty task list only stages a committed script), inside the same session CPU/memory ceiling as the worker
and its helper JVMs. They do not claim an extra node or a second reservation. Gradle uses a repository/toolchain/platform-scoped dependency home, no
persistent daemon, bounded worker count and JVM heap, and in-process Kotlin compilation. A thirty-second disk check
holds preparation when a staging build exceeds its budget or the volume has less than 1 GiB free. This is a runtime
guard, not a filesystem quota; configure host/volume quotas where a hard disk ceiling is required.

Build staging directories hold a process lock from creation through publication. Worker startup and build-cache
maintenance reclaim abandoned staging five minutes after first observing its owner lock released, protecting live builds even across JVMs.
Unpinned staging left by older releases gets a 24-hour grace period. Cleanup first renames abandoned directories
under the maintenance lock, then deletes them outside that lock; interrupted deletions resume on the next pass.

Preparation workers report their current phase and exclusive accumulated timings once per second. The job and
execution pages show download, verification, checkout, compiler wait, compilation, workspace creation, selection,
classification, archive, local-cache publication and upload progress. Reporting runs in a background thread;
stale reports are marked rather than presented as fresh progress. Reports are fenced to the active preparation
attempt and survive coordinator restart; timings are also uploaded as the accepted `preparation/timings.json` artifact. Complete metadata uploads up to
64 KiB use the existing capped internal journal, so their acknowledgement does not wait for an external-volume
flush. Partial and larger transfers retain their resumable upload path; background drain resumes any existing
external prefix after interruption.

A volume hold pauses new admissions and transfers that can consume storage. Lease renewal and status updates
continue. Workers with an active lease wait on the coordinator's explicit storage-hold response for input
downloads and preparation transfers, subject to their existing run limits. Other transfer outages keep the usual
bounded retry.

Regional archive and result reads use temporary files under `nomad/build-fetches`. The API and coordinator share
this directory. Their fetches hold a filesystem pin through local publication, and coordinator maintenance reclaims
abandoned scratch while leaving live transfers in place. Temporary files made by older releases have a one-day
grace period.

File inventories are complete background snapshots, including ordinary files, accepted logical aliases and
preparation archives. A cold or invalidated inventory waits at most one second on its request, then answers
503 with `Retry-After` rather than returning an empty or partial array. The maintained `lab files`, `lab stdout`
and `lab fetch` commands retry this state for up to 600 seconds (`LAB_FILE_LIST_TIMEOUT`, at most 3600 seconds).
The first inventory still pays for filesystem metadata enumeration; macOS batches both ordinary-directory and
CAS-size metadata, and repeated aliases share one size lookup. The local CAS path reads no accepted payloads for listing.
Snapshots expose their age, revalidate accepted version, job state, retention marker and volume availability in
the background, and expire after five seconds for active jobs or thirty seconds for ended jobs. Snapshot/size
caches and pending work are bounded; oversized completed inventories use a one-response handoff without
truncation. Ended-job validation also checks metadata for four mutable coordinator root logs, since final log
publication can follow the terminal database transition. A changed log invalidates the complete snapshot;
unavailable log metadata returns 503. This fixed background probe reads no log contents or CAS tree. A log
can still change between listing and download; downloads retain their existing length and checksum checks.

`SourceInputs` exports an approved Git tip and its reachable history only after its mandatory source-trust
callback succeeds. The archive contains Git objects, never the mirror's remotes, hooks, credentials or configuration.
Source export must itself run in the budgeted preparation/helper allocation so Git packing and compression are
charged to that allocation. The publication utility does not start an unbudgeted coordinator-side build.
Additional data inputs live under `lab-inputs/` and cannot replace committed code. Workers fetch the exact approved
ref from that local bundle and check out the full SHA. Git state is retained for committed profile entry points
that use `git ls-files`; no external Git source or provider SDK runs in this build path. Git symlinks are checked out
as ordinary blobs, preserving their committed content without following host filesystem links. Source inputs are
supplied through the private artifact service.

Prepared builds are atomically published with a checksum inventory. Cache identity includes the approved full SHA and additional input checksums,
OS/architecture, declared toolchain/build recipe, actual JDK identity and effective build budget. Git pack transport
bytes do not invalidate a build of the same approved commit. A lock
prevents duplicate builds within the cache; corrupted or incomplete output rebuilds before execution. Every
iteration gets a private copy, keeping measurements and profiles from changing the baseline. Caches default
to the allocation unless shared storage is configured. Set native `LAB_WORKER_CACHE_ROOT` to a cache volume with sufficient free space.
Linux templates set `cacheHostVolume: "lab-cache"`; the coordinator creates a dynamic `mkdir` host volume on each
managed ready node, without restarting the client. The job requests multi-writer access, and checksum-verified
builds are single-flight across allocations on that node. Cache eviction is limited to unused outputs/dependency
homes; a pin protects each build until copying into its attempt finishes. Maintenance scans run at most once per
node per minute, with a 32 GiB default cache target plus bounded active staging. Spot loss only loses a disposable cache. Normal queue
preparation/admission runs through the coordinator.

Preparation also opts into the consumer's shared corpus cache while retaining an isolated corpus output for
portable artifacts. The consumer owns fetching, locking and publishing complete collections. Native execution
keeps the user's normal cache home; Linux workers use `XDG_CACHE_HOME` under `/lab-cache/consumer` unless explicitly
configured. This reuses collections between allocations on a node; Spot termination still discards that node's
local cache.

For direct regional input reuse, configure `LAB_SHARED_INPUT_ROOT` and `LAB_SHARED_INPUT_URL` on preparation,
solve workers and the coordinator. The root is a persistent local input cache; the HTTPS URL is the regional
object store. Preparation publishes only selected inputs that are missing remotely and returns paths and SHA-256
checksums. Existing `corpus/` objects, including zstd objects, are reused; new bytes use immutable `input-blobs/`
content hashes. Corpus data is absent from worker uploads and coordinator artifact projection. A cold solve node
reads only its required files directly from the store, verifies them and reuses the local bytes. Immutable views
use hard links, retaining independent versions without per-job file copies. Native checking reuses matching local
files before considering a remote read. A genuinely missing native input requires one remote read.

Derived local blobs and views under `.lab-inputs` have an 8 GiB soft limit, configurable with
`LAB_SHARED_INPUT_MAX_BYTES`, and a seven-day idle expiry. Maintenance runs at most once per minute on cache use,
counts hard-linked bytes once, and evicts idle views before unreferenced blobs. Each concurrent solve and source
check holds a separate filesystem lock pin for its full input use. Process death releases its pin automatically;
active inputs can temporarily exceed the quota. Old interrupted transfers are removed only when their blob lock
is free. Consumer-owned collections, remote input objects and historical job artifacts are outside this cleanup.
Evicted views can be reconstructed from the job's saved input inventory.

For an incomplete native collection whose planner uses a POSIX lock at `.locks/<collection>.lock` (such as
Klause's MiniZinc corpus), lab operators can restore the selected source closure before planning. Choose an
accepted preparation that contains the exact required source members and has the approved source identities.
On the lab host, load the installed service environment and run the installed launcher:

```sh
set -a
. "$HOME/.config/eignex-lab/lab.env"
set +a
"${LAB_DATA:-$HOME/eignex-lab-data}/releases/current/bin/eignex-lab" corpus-restore ACCEPTED_PREPARATION_JOB COLLECTION
```

The command uses the native loopback signer to read the accepted objects, bounds each transfer to its recorded
stored size, and verifies stored and decoded sizes and SHA-256 digests. It installs only files missing from the
existing collection. Standard output contains a JSON receipt with verified paths, sizes, digests and which files
it restored. A conflicting local file, missing object or insufficient
space above the admission floor fails the command before the operator queues preparation. Each restored file is
published atomically, and the same command can resume after an interruption by clearing that collection's
abandoned staging. The accepted inventory covers that preparation's source closure. For a different selection,
first obtain its approved source inventory from the corpus
owner. An automatic fresh planner can fetch by digest when its adapter declares the required inputs up front.

Consumer adapters own their corpus formats, collection downloads and cache configuration.
The lab supplies `LAB_WORKTREE`, `LAB_CORPUS`, `LAB_REPOSITORY` and the output directory.
Optional generic corpus transport settings are `LAB_CORPUS_MIRROR`, `LAB_CORPUS_MIRROR_WRITE`,
`LAB_CORPUS_KEEP_PACKED`, `LAB_CORPUS_MAX_GB` and the preparation-only `LAB_INPUT_SIGNER`;
repository manifests can declare runtime tools, tags and consumer-specific environment settings.
The optional loopback `LAB_SHARED_INPUT_SIGNER` supplies short-lived HTTP capabilities to native workers;
no provider credentials enter manifests or consumer processes.
The portable input transport only uses HTTPS, metadata probes and conditional PUT. See the provider setup in
`deploy/infra/README.md`. Saved recipes and accepted preparations retain their original inputs and worker release.

A failed source build reports its bounded diagnostic tail (including exit signal, memory budget/cgroup limits, cgroup
OOM counters and host memory) through its authenticated attempt. The coordinator fences all sibling sessions and records
a permanent `source-build` failure, rather than repeatedly treating a compiler error as Spot loss. A stale generation
cannot fail replacement work. Failure acknowledgements are idempotent. Transport loss, killed/disappeared Gradle build
daemons, cgroup OOM kills, signalled build processes and actual allocation revocation continue to replace whole
unfinished iterations.
Preparation/build commands can explicitly report temporary dependency failures with exit `75` (`EX_TEMPFAIL`).
These exit through infrastructure recovery without calling the permanent build-failure endpoint or spending a
code attempt. Solver exit codes remain solver outcomes. Consumers must reserve this signal for infrastructure
failures; ordinary compiler errors and permanent invalid selections remain code failures.

Saved recipes are rechecked before source publication or allocation, and invalid saved schedules show a
`blockedReason` in `/schedules` and the queue page until edited. A malformed preparation selection fails once
with its diagnostic instead of returning a retryable service error. Unexpected coordinator selection errors
are fingerprinted by worker release, request and failure site; three matching errors fence the job, including
across coordinator restart and replacement workers. IO failures, admission holds and cancellation do not count.

Updated workers use process exit `70` (`EX_SOFTWARE`) for unhandled software failures and `75` for transport,
explicit temporary dependency failure or cancellation; a fenced worker exits successfully. A solve case whose
staged bench inputs are missing or differ from their declared checksums fails as that case, with exit `66`
(`EX_NOINPUT`) and a `FAILED` result naming the input, instead of ending its session: every replacement attempt
would stage the same bytes. After three positively observed unsignalled software exits at the same preparation stage
and worker release, without accepted preparation, the job fails with the exit, stage and release recorded. Nomad
kill/eviction, lost nodes, lease expiry, signals, OOM, missing task evidence and ambiguous exit `1` remain
infrastructure recovery. Manual job retry resets both counters and retains accepted results.

Targeted tests exercise real Git bundle export/checkout, trust rejection, build reuse/corruption recovery, helper
budgets and fenced failures. The connected Nomad test builds its fixture from source in the Docker allocation,
then exercises coordinator restart and forced allocation loss after arm A. Native macOS CI runs the same source
build and independent-supervisor contracts.

## Logs and execution reporting

`lab tail ID` reads a bounded projection of durable execution events in the usual `job.log`, including final
status and preparation failures. Restarting the coordinator reconstructs it from SQLite. Accepted iterations still ingest their files and central
checks if cancellation or permanent failure wins before the next reconciliation; the ended status is preserved. Ended jobs are not
continually rewritten, so trimming their files remains effective. `/jobs/ID/execution` renders sessions,
allocation/node identities, phase/generation, accepted iterations and budgets in the browser; JSON clients retain
the existing structured response.

Workers stream provisional stdout/stderr once per second in chunks of at most 64 KiB, with idempotent byte
offsets and an 8 MiB ceiling per stream. Output belongs to a session/iteration/generation directory and requires
the current signed allocation and attempt lease. `/jobs/ID/files/N.out` and `lab cat ID N.out` fall back to this
active attempt only while no accepted file exists. Revocation removes that fallback immediately; a late write
can reach only the old private attempt path. Accepted files and captures still come from checksum-verified whole
iteration commit and are never overwritten by streaming output. After the acceptance acknowledgement, the worker removes the private iteration worktree and captures so long
sessions do not accumulate one source/build copy per iteration. Interrupted unacknowledged attempts retain their
workspace until allocation GC; reusable verified caches remain. Full output becomes available after acceptance;
the execution page explains the provisional limit. Transport retry and log streaming never hold up a solver or its
lease heartbeat. Provisional logs remain visible in Files for diagnosis until normal job-file retention removes them.

Tests cover duplicate/mismatched chunks, size limits, authentication, stale ownership, accepted-file separation,
and durable event reconstruction without recreating trimmed jobs. The real connected test additionally requires
output to be visible before acceptance and the final log to report `DONE`, across coordinator restart and forced
allocation loss.

### Allocation-scoped preparation

Committed bench manifests may opt into independent preparation capabilities and an explicit same-OS output platform
through the `preparation` contract documented in [`lab-bench`](../../lab-bench/README.md#paired-runs-and-runtime-declarations).
Worker protocol 6 freezes that contract. Admission and autoscaling use its host selector for preparation while preserving
the job's location and purchasing policy; solves use the accepted output platform and their original selectors. Manifests
without this declaration share one constraint for preparation and execution. Cross-build recipes must themselves
produce the declared architecture; changing placement never converts a host binary into a target binary.

A preparation manifest sets `preparationTimeoutSec` and has no cases. The worker uses its existing allocation
identity, renewable attempt lease, process supervisor and CPU/memory reservation to build approved source inputs,
resolve selections, and publish checksummed source and corpus bundles. The result records portable `lab-source/`
and `lab-corpus/` paths rather than allocation filesystem paths. Solve manifests can carry the prepared corpus in
`inputCorpus`; workers verify and stage it before rendering commands.

Preparation acceptance is durable before planning. Lost allocations replace the same pinned preparation inputs;
accepted preparation survives coordinator restarts without completing an experiment or running preparation twice.
A source/build error remains a permanent failure, and cancellation fences preparation uploads and acceptance.
Capacity collection accounts for queued preparation as build demand under the same provider-neutral vCPU limit.

### Automatic preparation and admission

Set `LAB_NOMAD_QUEUE_SETTINGS` to an absolute JSON settings file based on [queue.example.json](queue.example.json)
in the API, runner and coordinator environments.

Replace the example's release, immutable launcher/image, node classes, datacenter, private API address and fingerprinted
`cpu.usablecompute`/logical CPU values. Declare the native target's usable CPU/memory ceiling and cloud targets within
the configured capacity pool's reserves. Each target's tags must describe its actual hardware. The native target
needs no `cpu:` tag: the API and coordinator add the family they detect on this machine, and refuse a native target
that declares another. A cloud target and its capacity pool declare `cpu:<family>` only when every instance type of
the pool is that family ([usage](../../docs/runs.md#optional-controls)); set the pool's OpenTofu `cpu_family` to the
same family so bootstrap refuses any other host. Worker images for the
same OS/architecture must use the same digest so prepared binaries can be shared across providers. Raw HTTP requires
an authenticated private network and `LAB_WORKER_PRIVATE_TRANSPORT=true`; the public operator listener is never a
worker endpoint.

The coordinator verifies repository ownership and trusted commit ancestry before exporting local Git bundles. Builds,
selection, corpus retrieval and archives run in budgeted preparation allocations. Accepted preparation publishes arms,
problems, cases, commands and its setup marker in one SQLite transaction. Reference filters and per-selection refill/caps are approved durably before the worker resolves files or packages
its corpus. Identical selection retries keep that approval even if reference rows change, and attempts cannot change
the approved problem identities. Interleaving and source checking retain their domain behavior. Reference rows are recorded from accepted results.

Admission fills native capacity first and spills compatible work into provider-neutral Spot pools. A job with a
native target among its candidates spills only once it is `localFirstMs` old (queue settings, default 600000; 0
spills as soon as the local machine is full): until then its preparation and further solves wait for the local
machine, unless a running cloud node already has room for them. On-demand requires
an explicit node selector; profiles do not imply it. Nomad also permits exact problem inputs and whole-run profile
limits on cloud workers. Reference solvers and schedules that remain local still respect those placement rules.
`caseMemoryMiB` is the default per-case memory allowance when a job has no bench plan (such as a profile) or before
preparation publishes one; bench plans supply their own per-case `resources.memoryMiB`, and `sessionMemoryMiB` covers
worker/helpers. Reservations respect the aggregate job CPU limit, the per-host parallel cap and each target's
CPU and memory ceilings. A session claims whole paired rows to fill its case slots.
The existing global provider vCPU limit bounds capacity growth, independent of provider and Spot pool count.

Queue settings are snapshotted per admitted experiment, and source SHAs, inputs, release and templates remain pinned
across coordinator restarts and configuration changes. Lost workers are replenished while others run, within the
infrastructure retry limit. Pending solve sessions do not request capacity once all work is claimed. Source checks run
on a bounded background queue so slow checker installation/execution does not stall capacity health or reconciliation.

A solve worker runs several attempts at once, one whole paired row each, and refills a freed case slot with the next
row whose arms all fit, rather than waiting for every row of a multi-row attempt to finish. Each claim carries a name
the worker chose, so a retried request returns the same attempt; the session's free slots are its budget's
`parallel` less the slots of its running attempts. A lapsed lease, a lost allocation or a provider retirement ends
the session and returns every row it was running, whole. After a missed Nomad heartbeat, Linux allocations have 60
seconds to reconnect on the same allocation before Nomad declares them lost. The worker must still keep its Lab
attempt lease current. A drain continues to stop work at its own deadline.
A worker whose coordinator does not echo the claim name, and
an older worker that names none, keep one attempt at a time. Schema step 22 adds `claim_id` and relaxes the
one-active-attempt-per-session index to unnamed claims. A controller that predates it refuses the upgraded database:
to roll back past it, stop every solve session, then with the controller down run
`DROP INDEX active_session_claim; CREATE UNIQUE INDEX active_session_iteration ON iteration_attempts (session_id) WHERE state IN ('claimed', 'preparing', 'executing', 'uploading'); PRAGMA user_version = 21;`
(the extra column is harmless to it).

Runtime pruning is documented in [setup](../SETUP.md#runtime-pruning). Keep active worker releases
immutable and retain frozen retry recipes. Reconciliation delivers cancellation and stop intents before allocation
state is considered disposable; historical job results and provenance are never runtime-pruning candidates.

The coordinator sizes each solve session automatically from the case's CPUs (`resources.cpus` / `processors`),
`simultaneousArms`, and the queue's `maxSessionVcpus` (default `4` vCPUs). Solve sessions reserve
`cases × caseCpus × 1,000` mCPU with no extra worker-overhead core (for example 4,000 mCPU for 4
1-CPU cases, tiling 8-vCPU cloud nodes cleanly and filling the 4 performance cores on an M4
Mac in one worker JVM, while shrinking down to a single case—1,000 mCPU for a 1-CPU case—to fit
remaining slots or warm cloud node CPU/memory gaps). For `simultaneousArms`, the minimum for one full row
(`rowWidth × caseCpus` vCPUs)
overrides `maxSessionVcpus` upward and granted slots are rounded to whole multiples of `rowWidth`. Recording modes
(`measuresCli`) keep one case per session. Every full reservation counts toward `maxVcpusPerJob`.
The scheduler skips smaller targets and waits if the remaining budget is too small. Native reservations
control admission and cloud quotas also enforce the limit at runtime. A target template's `parallel` does not limit
that. While rows wait, the queue fans out across additional sessions—both on free local cores (up to `LAB_MAX_PARALLEL`
cases combined) and across cloud nodes—until all of the job's solve sessions together reach `maxVcpusPerJob` (default
16); `maxSessionsPerJob` and uncovered pending rows bound the count too.
Preparation reserves at least 3 vCPUs independently of solve width. The default `preparationBudget` is
3 vCPUs and 6,144 MiB. Larger configured CPU budgets apply in full. Smaller ones scale up to 3 vCPUs with
memory scaled proportionally up to the target's limit. A cloud preparation grows further into what one
running node of its target leaves idle (the coordinator's ten-second node sample, less every unregistered session of
that class): at most the node's logical CPUs divided by `maxConcurrentBuildsPerNode`, the target's budget and
`maxVcpusPerJob`, in whole vCPUs with memory in `preparationBudget`'s proportion. Workers size Gradle workers and heap
from the manifest budget. Sessions from the same experiment share a node whenever those resources fit.
`perHostParallel` optionally caps same-job cases on each node and is unset by default. These live limits apply
independently of frozen experiment sources and prepared inputs. A worker larger than the job ceiling is admitted
once so large requests remain runnable. Workers affected by a sharing-policy change finish their current iteration
before retiring.

A session holds only as many cases as its target's memory fits at each case's planned `resources.memoryMiB` (or
`caseMemoryMiB` without a bench plan), and reserves only their CPUs. The coordinator logs at startup each cloud target whose memory holds fewer cases than a session
as wide as the target runs at `caseMemoryMiB`, with what its pool could hold: give such a target its pool's memory, or a pool with at
least `caseMemoryMiB` per vCPU, or the rest of each of its nodes idles.

Each solve case's record keeps its process's peak resident memory as `labExecution.resources.maxRssKiB`: the process
supervisor's launcher reads `getrusage(RUSAGE_CHILDREN)` after the case process exits (the largest resident set among
it and the descendants it waited for, as GNU time's `%M` — the single largest child process, not the simultaneous sum
of concurrent wrapper and solver processes), so nothing extra runs while the case is timed. A case whose
launcher was killed (one that outlived its stop grace), a platform other than macOS or Linux x86_64/arm64, and a
supervisor or worker older than this leave it out. Cloud workers start their supervisor from the worker image; the
Mac's runs from `supervisorLauncher`, so its cases are measured only once that names a release with this launcher.
`lab memory ID` (`GET /experiments/ID/memory`) gives the measured count and the p50, p95 and maximum in MiB, overall
and by arm, to size each bench's per-case `memoryMiB` (or `caseMemoryMiB`) from.

Cold compilation uses the worker's CPU/memory reservation, Gradle worker and JVM
processor limits, and at most `maxConcurrentBuildsPerNode` compilers per node
(default 2). Shared cache locks deduplicate builds and warm hits bypass compiler
slots. Preparation placement reserves the same slot count across experiments, excluding full nodes until
a preparation ends. One unbound preparation per cloud class prevents concurrent placement from overbooking
those slots. Capacity packing respects that limit within the existing pool and global vCPU ceilings.
Waiting jobs preserve spent costs and do not start their active clock before preparation is claimed.
Process-owned tickets order cold compilers; a cancelled or dead waiter cannot retain its place indefinitely.
Oversized literal commands remain intact in `cases/<index>/command.sh`
artifacts without overflowing result metadata.

Warm build and bundle caches walk their inventory and reuse checksums only while file identity, size,
modification/change timestamps and executable state match a local verification receipt. Changed files are
hashed again; missing receipts are rebuilt by checksum verification. Filesystems without reliable fine-grained
change timestamps use full verification. Each solve resolves only its case's shared model, data and include
directories, rather than rechecking the experiment's entire shared-input inventory.

`workerReplaces` explicitly approves older worker release IDs for a compatible
infrastructure patch. New solve admissions and infrastructure replacements then
use the current pinned worker image/launcher and record its new release ID. The
consumer experiment, resolved commits, arguments, budgets, corpus bundles and
accepted results remain unchanged; original manifests and submissions remain
immutable. Releases not listed retain their existing worker runtime.

### Warm worker I/O

Cache observations and the full-size preparation regression are described in
[PREPARATION-PERFORMANCE.md](PREPARATION-PERFORMANCE.md).

Preparation runs only the requested runtime build tasks. The worker init script excludes every Gradle
`AbstractTestTask` before dependency graph resolution, including custom and subproject test tasks, so their
test compilation and fixture dependencies are omitted too. JVM CLI preparations also disable native release packaging.
For Klause builds on Linux ARM64, a worker init script skips KBuild's publication setup because Kotlin/Native
does not register the root publication there. For historical Klause revisions whose MiniZinc task has no ARM64
artifact, it stages the checksum-verified MiniZinc 2.10.1 ARM64 compiler and standard library in the task's declared
workspace. The source revision and placement policy stay the same. The compatibility script only contributes to
the build tree identity for Klause on Linux ARM64.
Build and Gradle dependency cache identities use the actual toolchain, recipe, platform and JVM rather than the worker
release, so worker patches keep warm entries; explicit custom toolchains remain distinct.

Workers reuse verified input distributions across allocations under `LAB_WORKER_CACHE_ROOT/inputs`. The node-local
cache keeps an 8 GiB soft limit and seven-day expiry; process-owned pins protect readers during staging and compilation.
Cold preparation seeds its published distribution from the verified private source tree, using a filesystem clone when
available, instead of decompressing and rewriting the ZIP it just created. The source inventory is checked against the
published bundle before promotion; readers still receive private copies and the existing cache size limit applies.
Prepared ZIPs use buffered output and fast compression for source text, while already compressed JARs, Git packs and
other compressed formats use uncompressed DEFLATE framing to avoid repeated compression. Discarded compiler directories are pruned
before traversal. Cold publication logs inventory time, ZIP writing time, input bytes and compressed bytes separately;
cache observations include ZIP verification and lock wait time, so slow cold reads can be separated from reuse.
A separate node cache under `LAB_WORKER_CACHE_ROOT/archives` reuses the complete ZIP when verified file checksums,
executable state and directory layout match. Its 2 GiB compressed-size soft limit and seven-day expiry protect disk;
active publishers hold process pins, and crashed staging follows the same five-minute orphan grace as build staging.
Metadata receipts avoid rehashing unchanged private files, while changed inputs, executable bits, empty directories or
corrupt ZIPs invalidate reuse. Custom recipes retain their complete inventory. Uploads opt into cross-job reuse: the coordinator checks an
existing archive's SHA-256, then durably links the immutable artifact into the requesting job without transferring it again.
A disposable index has a 4096-hint soft limit with seven-day expiry (pruned on publication, at most once per minute);
it retains no archive data itself. Missing, expired, deleted or corrupt sources fall back to resumable uploads.
Each worker session receives a private copy, using filesystem clones where supported, and cannot modify the cached distribution.
Within one serial worker session, unchanged private workspaces are reused between iterations. Each reuse verifies a sealed
inventory including installed measurement launchers and provenance captured for that stable private path. Generated outputs
are removed; changed or missing sealed files discard the workspace and repeat trusted setup. No mutable workspace is shared between sessions. This avoids
copying thousands of files and starting provenance JVMs for every case. Session workspaces live under
`LAB_WORKER_CACHE_ROOT/workspaces` on the cache volume, enabling private filesystem clones without cross-volume byte copies. On APFS, an atomic directory clone avoids
a separate copy transaction for every source file; unsupported filesystems retain the portable copy path.
Normal worker exit removes its workspace; process-owned locks protect active sessions while background cleanup reaps
abandoned sessions after crashes. Cached distributions remain immutable and bounded separately.

Cold input downloads stream bounded HTTP ranges directly into extraction. The archive and each declared file are hashed
as bytes pass through; publication checks the complete archive (including its trailer), file sizes and metadata before
atomic promotion. No temporary compressed archive or duplicate file checksum pass is needed. Before downloading,
a default runtime cache miss searches the node's pinned build cache for an identical approved file inventory. A verified matching
build can be cloned directly, avoiding archive download and extraction entirely; changed or unmatched builds fall back
to the verified stream. The cache limit still accounts for every materialized distribution. Trusted private copies bind
verified source inode/ctime before and after copying and record the new private inode metadata. Unchanged copied files
need no checksum reread; trusted setup changes are hashed during sealing. Warm checks of trees with 512 or more files issue their
no-follow stats concurrently ahead of the walk, overlapping cold-metadata latency; only the walk's own stats decide validity. Filesystems without reliable identity/ctime
retain full checksum verification. Runtime bundles retain the complete approved inventory. Cache layouts have separate identities,
and existing full cache hits remain reusable.

Solve results totaling at most 1 MiB across 128 distinct blobs use `/commit-inline`: one authenticated request publishes verified,
filesystem-synced blobs and accepts the iteration durably. Empty and duplicate blobs are supported. Larger iterations use
the bounded packed paths described above; individual captures above the packed byte limit retain resumable uploads.
Successful chunk acknowledgements supply the next offset, while ambiguous responses re-query progress.
Workers fall back to the original protocol when a coordinator does not support inline acceptance. Storage is freshly
validated before each bounded batch, and accepted-manifest retries retain the same fencing and idempotency rules.
Small commits use a separate bounded I/O dispatcher so bulk input/output streams cannot occupy all their execution slots.

Cloud workers compress their results in transit to reduce cloud egress. A coordinator that decodes zstd request
bodies says so in its registration reply's `X-Lab-Accept-Encoding: zstd` header, for sessions on cloud targets only.
A worker that sees it sends `/commit-inline`, `/commit-packed(-large)`, `/uploads-packed`, `/commit(-large)` and live
`/logs` chunks with `Content-Encoding: zstd`, only when that makes the body smaller. Each body is one zstd stream with a
16 MiB window, its blobs ordered by artifact name, so a case's `result.json` matches the solve record it embeds and a
batch's cases match their repeated build provenance. Such a worker tries `/commit-packed` before `/commit-inline`,
since raw blobs encode far better than base64. A packed body is encoded once into a temporary file that every retry
resends. The coordinator decodes before reading anything else. Blobs, their sha256, stored bytes and every size limit
stay those of the decoded body, and an encoded body is also refused past the worst-case size of its limit or a zstd
window above 16 MiB. Resumable `/uploads/<sha>` ranges and the worker console stay
raw. Older workers ignore the header and older coordinators never send it, so no queue setting gates it.

The same cloud sessions get `X-Lab-Accept-Records: compact`. A worker that sees it sends each case record as the lab
stores it (`StoredRecords.compact`), but with the producer record in its stats left whole. The build provenance goes as
its `buildProvenanceRef`, and the bench envelope goes without the `details` that repeat the record. Each distinct
provenance goes ahead once per session: `GET provenances/<sha>` asks whether the coordinator keeps it, and
`PUT provenances/<sha>` sends it. The coordinator refuses a record whose reference it does not keep, then inflates every
compact record before reading it. Projections, the stored record and every reader see the record the worker had. A bench
case's `out/result.json` is left out when its record holds the whole content. The coordinator writes it from the record
as that case's artifact, so `lab files`, `lab cat` and `lab fetch` keep serving it. Its content is the adapter's. Its
bytes are those of the lab-bench writer, which an adapter with another JSON writer may not match. Retries offer the same
compact result and are matched against it. A coordinator rolled back below this release refuses the compact commits of
cloud sessions that registered with it, so drain or replace those sessions first.

Signing keys are cached for at most thirty seconds; token signatures, expiry and allocation ownership are checked on every
request. Unknown key ids trigger a bounded refresh for rotation, and expired key sets cannot authenticate during a failed
refresh. Background completion wakes admission and reconciliation immediately instead of waiting for the polling interval.
Worker output records `worker timing:` lines with staging, execution, output and byte counts for measuring warm overhead.

A native target may set `LAB_WORKER_API` in its trusted template environment to the coordinator's loopback URL. The same
setting follows explicitly approved worker-runtime replacements. An optional coordinator `privateBindAddress` adds a
second listener while keeping loopback control access; it requires `privateNetwork: true` and an authenticated private
interface. This allows a private network proxy to reach workers without multiplexing bulk traffic through an SSH tunnel.
