# Usage

[Setup](../deploy/SETUP.md) · [Complete command list](../deploy/lab)

Use `deploy/lab` and the authenticated HTTP API at `https://lab.eignex.com` from consuming repositories.
SSH access, host discovery and server administration belong to agents explicitly working on eignex-lab
operations. Report a concrete operational dependency to that owner instead of opening a server session.

## Run a paired experiment

Save one request with the baseline first, the candidate second, and the repository's case selection shared by both arms.
For example, `pair.json` selects one Klause case:

```json
{
  "name": "php4-ab",
  "description": "Measure the candidate revision on php4",
  "repository": "Eignex/klause",
  "bench": {
    "manifest": "klause-bench/lab/bench.json",
    "request": {"parameters": {"suite": "dimacs-core", "name": "php4", "timeout-ms": "1000"}}
  },
  "configs": [{"label": "baseline", "ref": "main"}, {"label": "candidate", "ref": "my-pushed-branch"}]
}
```

```sh
job=$(deploy/lab run pair.json | jq -er .id) && deploy/lab wait "$job" && deploy/lab cases "$job" --paired
```

Use sweep history to choose cases worth investigating. Exclude saved sweep and automatic confirmation measurements
from solver-session comparisons. Use an older revision as the baseline by submitting its ref and running it fresh
with the candidate in the same job. To compare settings at the same revision, set `base.ref` and give each
configuration its own `param.<key>` overrides. The consuming repository owns the manifest, case selection,
solver settings and seed expansion. Use `repeats` for repeated rows.

Each workload, seed and repeat runs all arms on one machine in one worker attempt. The lab chooses compatible
placement automatically and may use different machines for different rows or for preparation. When a worker is
lost, the lab reruns the entire unfinished row and retains the failed attempt's costs. Accepted rows stay accepted.
The paired report shows both outcomes and the accepted host. Timing labels distinguish time to best, solve time
and wall-clock elapsed time. It marks instrumented cases and includes a retained gap bound when present. Pending, missing and older rows
without a verifiable common attempt are marked unpaired. Submit two arms for this report. For complete case records,
including witness checks and the accepted resource receipt, use `deploy/lab cases "$job" --json`.

## Job records and execution

`deploy/lab files 7 --json` includes the accepted preparation archives' stored `sha256` alongside their sizes.
Regional archives are listed without downloading them. Reading their usual `preparation/<commit>.zip` file URL
fetches and verifies the accepted bytes on demand; the response ETag carries that same SHA-256. A trimmed job
does not regain its archives through this route. An unavailable accepted archive fails explicitly rather than
silently disappearing from a supposedly complete listing.
`lab fetch` leaves those archives on the lab, so a cloud build stays in its regional store; `lab fetch --builds 7`
downloads them too.
`lab fetch` verifies listed SHA-256 hashes before publishing or resuming a file, then checks the retained
files again before reporting completion. Files without a listed hash retain the transport and size checks.
A failed download leaves `lab-fetch-missing.json` with its reason. Accepted names that differ only by ASCII
case require a case-sensitive destination; the client refuses an incompatible destination before overwriting files.

The HTTP service needs the same `LAB_SHARED_INPUT_URL` and loopback `LAB_SHARED_INPUT_SIGNER` configuration
as the coordinator to retrieve regional archives. Already projected archives remain readable without that store.

The examples below use `7` as the job ID. Use `deploy/lab show 7` for job-level errors and `deploy/lab fetch 7`
for the recorded artifacts. `base` supplies shared arm values, `configs` overrides them and `grid` crosses sets
of values for experiments with several configurations.

For ordinary single-threaded jobs, omit **`"sessionVcpus"`** (or submit **`"sessionVcpus": 1`**). Each cloud solve
session gets one case slot and reserves 1.25 vCPUs, including 0.25 for the worker JVM and helpers. The lab trims that
allowance if needed to fit the target or the job's remaining CPU budget. Native sessions use one core. Paired arms run
sequentially in the same attempt at this width. For simultaneous timing comparisons, use `simultaneousArms` below.

`sessionVcpus` is a positive integer that sizes each worker session (not the job's total vCPUs). A session runs
`max(1, sessionVcpus - 1)` cases at once, divided by a case's CPUs when it needs more than one (at least one case). A
session claims whole rows until they fill those case slots.
While rows wait, the lab adds sessions of that width, on other nodes when one is full, until the job's sessions
together reach the queue's `maxVcpusPerJob`; a session wider than a worker can hold is narrowed to fit. On the local
machine a job's sessions together hold at most its `sessionVcpus`.
The job's preparation gets the same vCPUs, at least the queue's `preparationBudget`, with memory scaled in proportion,
both within what the chosen worker offers, so a larger `sessionVcpus` also builds faster. A cloud preparation also takes
what a running node leaves idle, up to that node's share per compiler slot, so a small job's build need not crawl on
two vCPUs of an otherwise idle node; solves placed there, and work still waiting for a node, keep theirs. Jobs only the
local machine may run have `sessionVcpus` capped at its `LAB_CORES`, a Mac's performance cores; other jobs keep up to the
widest worker's, and their local sessions are narrowed. Without `sessionVcpus`, the lab's default
(`LAB_DEFAULT_PARALLEL`, 1) applies — or `arms × case CPUs + 1` when `simultaneousArms` is true with multiple arms;
recording modes always default to 1.
`lab session-vcpus <id> <n>` changes it for a running job. Pending solve requests are issued again at the new width.
Bound workers keep their grants, and accepted rows and preparation remain available.

A session narrowed by remaining capacity can hold fewer slots than a row has arms; the row then still runs whole
in one attempt, but its later arms start as earlier ones finish, so arms see different contention by launch
position. For paired timing comparisons, set `"simultaneousArms": true`. Omitting `sessionVcpus` sizes each session to
`arms × case CPUs + 1` automatically (for example `3` for two CPU1 arms, or `5` for four CPU1 arms — more than the
Mac's four performance cores, so a cloud node runs such a job); set `sessionVcpus` explicitly when a bench planner
declares more CPUs per case than the spec. Automatic placement then admits a solve
session only when its granted CPU and memory hold a whole row, and otherwise waits for such a grant instead of
starting narrower. A worker never starts a row its free slots cannot hold, so every arm of a row starts at once.
A job whose `sessionVcpus` or the lab's limits can never grant that many slots is refused with the `sessionVcpus` it needs;
lowering `sessionVcpus` below that on a running job is refused.

A worker keeps its case slots full: each row runs as its own attempt, all arms together, and as soon as one
row ends the worker claims the next row whose arms all fit the slots it has free, while its other rows keep
running. If a worker is lost before accepting a complete row, the lab replaces that unfinished row as a whole;
it never combines arm A from one machine or attempt with arm B from another. Accepted rows remain accepted.
Retain failed-attempt and preparation costs, and investigate repeated losses as an operational issue separately
from the validity of completed same-machine pairs.

`lab retry <id>` queues a failed or cancelled job again and runs its unfinished cases. To run some workloads of an
ended bench job again, for example its failed cases after a fix, `lab rerun <id> [case...]` (`POST /jobs/<id>/rerun`
with `{"cases": [...]}`) queues a new job, `<name>-rerun-<id>`, with the same recipe and commits and its
`bench.frozenCases` set to those cases' workloads, every arm of each; without case indices it takes the job's failed
cases. The original job keeps its records. The new job plans afresh and is placed automatically. When the planner now
resolves different input bytes for a frozen workload, preparation refuses it and names the expected and planned input
paths and SHA-256 digests.

The reference catalog stores results with their source identities and solver versions. Reference refresh schedules
use those records to select cases that still need a result.
Use `deploy/lab references --json <query> [solver] [verdict]` to retain complete reference metadata, including
source bindings, versions, validation and stale status. The default output is a compact table.
MiniZinc reference cases retain the compiler binary hash and version, the selected solver's canonical ID,
registered version, executable hash and configuration. Missing versions fail preparation. Identity preparation
spends the case's time allowance; the remaining allowance goes to compilation and solving. Reference completion
markers are native claims, separate from independent assignment or proof validation.
Kissat and cvc5 reference records retain the reported solver version and executable SHA-256;
Clasp records retain its immutable Docker image ID and execute that image rather than its mutable tag.
These identities include the adapter policy and fixed solver options. Identity lookup must succeed and
spends the case allowance before solving. Historical rows retain the identity fields available when they were recorded.
For a focused reference receipt, the committed `com.eignex.lab.cli.MainKt reference` entry point accepts `OUT` from
the lab when `out=` is omitted. `lab-solvers/src/test/resources/reference/affine-objective.mzn` is its deterministic source
control; an instrumented capture establishes adapter consumption, not throughput or independent checking.

For an LP or AMPL NL pair, use the repository's ordinary bench manifest and add a config with
`"backend": "reference", "solver": "scip"`. Use the same input selection, seed and solve budget for both arms.
The SCIP reference runner uses absolute feasibility tolerance `1e-8`, absolute optimality gap `1e-7`, zero relative gap,
SCIP epsilon `1e-9` and infinity `1e20`. Set the corresponding Klause feasibility and optimality tolerances
explicitly. Klause reads LP and AMPL NL coefficients and bounds literally, so use fixtures whose declared nonzero
coefficients and finite bounds are well inside SCIP's numerical limits.

The reference runner passes the original model bytes to SCIP, retains the native verdict and keeps its solution
in `.sol` and `finalWitness`. LP retains the solver's original names. For AMPL NL, `xN` denotes the zero-based
original variable ordinal. Reader rejections appear in `stats.unsupported`. Unavailable witness checking is
reported separately and leaves the native verdict available. Omit `tags` so the lab selects a compatible worker
with the SCIP image.

**Auto placement is preferred and is the default for ordinary experiments, profiles and bench-adapter runs.**
Omit `tags`, or use `"tags": []`; the lab chooses placement automatically. Idle local capacity
is used first: a job the local machine could run waits for it, and the lab starts a cloud node for that job only once it
has waited ten minutes (`localFirstMs`), so the cloud works through a queue that has piled up. A cloud node that
already has room takes such a job at once, and cloud-only work never waits. Local and cloud workers can share the same job.
Hardware or market selectors can narrow the compatible workers when a measurement needs them. Automatic cloud placement
prefers Spot. On a shortage (a launch failing with `UnfulfillableCapacity`, or the provider reclaiming a running
instance) work moves to another compatible Spot pool, and a configured
equivalent on-demand pool is bought only after several jobs or one long wait (see the Nomad runbook). Explicit `spot` or
`!on-demand` tags disable that fallback, while `on-demand` or `!spot` requests on-demand directly.

Priority controls native and cloud admission, Nomad job priority, and native iteration claims; sweeps and reference runs win equal-priority ties on the local machine.
Locally eligible jobs below a cloud pool's growth priority may reuse compatible existing cloud capacity once no higher-priority job has an unallocated cloud session competing for it;
they do not reserve workers that require new capacity. Higher-priority pending cloud sessions also hold lower-priority work off compatible cloud pools (and reprioritizing a job retires lower-priority unallocated cloud sessions), and when a lower-priority waiting backlog has already exceeded `localFirstMs`, newer higher-priority work enters the cloud ahead of it. An unallocated cloud worker (preparation or solve) yields its slot when
compatible native resources become available, and moves off a full cloud pool when another compatible cloud pool has ready free capacity. A bound attempt keeps its machine through the complete row.
`lab placement <id>` and the job page distinguish requested slots, executing claim concurrency and slots
awaiting allocation. Preparation, transfers and idle reservations do not count as executing solver slots.
Lower-priority local workers yield between iterations when compatible higher-priority work arrives or is
reprioritized, whether either job is automatic or local-only. Running paired iterations finish and accepted results
are kept when the job resumes; cloud workers continue. Higher-priority work that is bound and preparing on a cloud node, or whose
rows cloud workers are running, does not hold the local machine idle: lower-priority local work keeps it until that
job waits for a worker again. Nor does higher-priority work already running locally at its full width (its local
sessions hold its `sessionVcpus`, such as a one-vCPU sweep or confirmation): lower-priority work backfills the rest of the
machine, and yields between rows again when that job needs more room. While a scheduled run ranked above it runs
locally, backfill leaves `nativeHeadroomCores` cores free; beside a confirmation, which decides whether a regression is
real, it leaves `confirmationHeadroomCores`. Both default to 0: local solves together never hold more than the Mac's
performance cores, and local builds run at a lower priority beside them.
Local-only placement, including a required `local` tag or excluded `cloud` tag, is reserved for sweeps and references.

## Repository benchmarks

Submit repository-owned benchmarks with `deploy/lab run experiment.json`. The experiment selects the repository
and its committed `bench.manifest`; `bench.request.parameters` goes to that adapter. Its manifest owns build tasks
and the planner, and its plan owns the commands, runtime checks, metrics and artifacts. The lab has no per-repository
capture command or backend probe. See the [bench SDK contract](../lab-bench/README.md) and the selected repository's
bench documentation for manifests and request parameters.

A request with `bench.frozenCases` fixes the workload count. The lab rejects an impossible simultaneous row
before queueing preparation if even the smallest valid case resources could not fit. It also checks whether
the known workload count and case time limits already require `"confirm": true`. Reference arms supply CPU
and timeout through their arm settings. Bench planners still determine their cases' actual resources and
runtime requirements, which the lab checks after preparation. These checks use the configured workers and
keep the lab's automatic placement.

If the accepted plan needs a wider session and a compatible worker can supply it, the job pauses before any
solves start. Run `deploy/lab session-vcpus <id> <n>` with the width in the job message, then `deploy/lab resume <id>`.
If the plan exceeds the experiment-hours limit, inspect the estimate with `deploy/lab show <id>` and use
`deploy/lab resume <id> --confirm` to accept it (`POST /jobs/<id>/resume?confirm=true`). The job keeps its
accepted preparation and the active time already charged to its whole-run limit. It can still be cancelled.
`deploy/lab wait` reports a held admission and exits with status 1 so the caller can act on the message.

## Profiles

Profiles require an explicit repository, build tasks and JVM classpath (or a committed script in JSON).
Only committed code in Eignex repositories runs, from `main` or trusted branches. Profiles default to ten minutes,
capped at two hours; `--timeout` uses seconds. Scripts own their instrumentation; JVM mains record JFR.

```sh
deploy/lab profile --repo Eignex/eignex-lab --build installDist \
  --classpath 'lab-app/build/install/eignex-lab/lib/*' --timeout 600 \
  com.eignex.lab.cli.MainKt main "Startup capture" -- check
```

## Optional controls

Repository bench jobs may set top-level `"measurement": "native-startup"` for worker-owned
MiniZinc discovery sampling. Submit the existing experiment JSON with `deploy/lab run`; omit
placement tags as usual. This mode defaults to one vCPU and marks every case instrumented,
including cases where sampling is unavailable. Its times are not ordinary runtime measurements.
It is the only `measurement` mode a bench job accepts: the CLI-recording modes (`resources`, `jfr`, `compilation`,
`compilation+log`, or `lab run --measurement`) are refused on bench submissions, whose recording settings belong
in the suite request.

On Mac, a private wrapper identifies the case's supervised process tree. The worker considers
only an executable named `minizinc` within that case's private worktree, with exactly one argument:
`--config-dirs` or `--version`. Process start identities, ancestry and executable metadata are
checked before and after sampling. After a query has lived for 500 ms, the worker may run
`/usr/bin/sample` for one second at 10 ms intervals. Each sampler has a two-second ceiling,
zero stop grace and its own file-size limit; at most two captures are attempted per case.
Capture setup spends the original case allowance; the remaining case limit is rounded down to
whole seconds before launch. Capture also spends the remaining whole-run and lease allowances. Cancellation closes
the sampler's supervisor connection; it does not signal or wait for the query being observed.
The helper's two-second execution limit is separate from the remaining containing allowance.
Symbol lookup follows sampling; a verified report requires the target to remain alive and retain its identity through both.

Accepted artifacts are under `cases/N/native-startup/`, accessible through authenticated
`deploy/lab files ID --json` and `deploy/lab cat ID PATH`. Receipts bind session, case, attempt
generation, worker, source commit, query, executable metadata, PID/start identity, CPU observations,
sampler exit/signal, elapsed time and cancellation. Only samples whose target still matches after
capture are marked `captured` and `sampleVerified=true`; bounded partial samples remain explicitly
unverified. Temporary output is outside the accepted case directory. Non-Mac workers,
missing tools, denied permissions, exited targets and incomplete captures retain explicit
unavailability; absent CPU observations remain null. No matching query observed is not proof
that startup was fast: discovery may finish between polls or lie beyond the 128-descendant scan.

Sampling uses the existing worker account without sudo. Native call stacks can identify blocked
calls, but do not supply a filesystem or scheduler timeline. Those traces remain explicitly
unavailable; a captured stack does not by itself certify a filesystem-versus-descheduling cause.
Automatic placement, containing deadlines, accepted paired rows and failed-attempt costs remain
authoritative. Sampling success does not qualify a compiler repair or a performance benefit.

Most jobs omit hardware and recording options:

```sh
deploy/lab run --tags 'arch:x86_64,simd:avx2,!spot' experiment.json
```

`--tags` requires comma-separated labels; `!` excludes one. Detected architecture/SIMD tags and custom node labels
are supported. Capability tags do not prove which instructions a benchmark executed.

Workloads that require a particular microarchitecture can declare a `cpu:` tag. Each names one microarchitecture, which the lab
derives from what the machine itself reports, next to its `arch:` and `simd:` tags, never from an instance-type name:

| Tag | Detected from |
| --- | --- |
| `cpu:apple-m1` … `cpu:apple-m4` | the macOS brand string, such as `Apple M4 Pro` |
| `cpu:graviton2`, `cpu:graviton3`, `cpu:graviton4` | the Arm CPU part in `/proc/cpuinfo`: Neoverse N1 (`0xd0c`), V1 (`0xd40`), V2 (`0xd4f`) |
| `cpu:zen2` (and `zen1`, `zen3`, `zen4`, `zen5`) | the EPYC model number's generation digit, such as `AMD EPYC 7R32` |
| `cpu:icelake`, `cpu:sapphirerapids` | the Intel CPU family and model in `/proc/cpuinfo` (6/106 or 6/108, 6/143) |

Other CPUs, and machines whose cores disagree, have no `cpu:` tag. A label in `LAB_NODE_TAGS` cannot set one.
The local Mac carries the family it detects, `cpu:apple-m4`; that tag matches only the local machine, so it suits
jobs that stay local, such as schedules. An older bare `apple-m4` label is still an ordinary operator label; require
`cpu:apple-m4` instead.

Cloud capacity grows before its nodes exist, so a cloud pool offers a `cpu:` tag only when its settings declare it,
and its hosts are checked against that family when they boot; one that reports another never joins
([cloud infrastructure](../deploy/infra/README.md)). Pools of a single CPU family
declare it: `cpu:zen2` (AVX2 pools), `cpu:graviton2` (NEON), `cpu:graviton3` (SVE) and `cpu:graviton4` (SVE2). The
AVX-512 pools mix Ice Lake and Sapphire Rapids instances and declare no `cpu:` tag, so `simd:avx512` alone can place
one job's rows on either; each of their nodes still reports its own family (its Nomad node meta `lab_cpu_family`),
and each case's CPU model is in its metadata.

The API and experiment JSON files use the same flat array:

```json
{"tags": ["arch:x86_64", "simd:avx2", "!spot"]}
```

`tags` is the only placement input for experiments and schedules; the retired `nodeTags`, `host`, `auto` and
`machines` submission fields are rejected.

To replace a job's tags before admission, use `deploy/lab tags 7 'arch:x86_64,!spot'`, or POST
`{"tags": ["arch:x86_64", "!spot"]}` to `/jobs/7/tags`. `deploy/lab tags 7` clears the selector and restores auto
placement. Once source preparation or session admission starts, the recipe is frozen and tag edits are refused.

Schedules use auto by default. Repository recipes may require `"tags": ["local"]`. Reference runs default to
local placement. Schedule responses expose the editable tags format.

Spot interruption is normal worker replacement. A provider warning stops new claims immediately and gives
the current row at most 45 seconds to finish inside the host's 60-second drain. Accepted rows remain accepted;
an unfinished row is replaced in full, preserving its spent allowance and all failed-attempt costs.
Workers send bounded resource checkpoints every five seconds and on retirement, independently of result
publication. `/jobs/ID/execution` exposes each session's latest `resources` with the explicit
`worker-cumulative-lower-bound` scope. These counters include child processes, are cumulative within one worker,
and must not be summed across its snapshots or treated as a final total. Later cleanup/delivery CPU remains
unknown. Authenticated checkpoints may arrive briefly after fencing; they cannot renew work or accept a case.
Nomad-assigned pending preparations reserve their node's compiler slots before image pull and registration,
allowing other preparations and replacements to be placed without granting an early worker claim.

A declared input checksum mismatch is a permanent preparation failure: the job stops with the path,
declared SHA-256, local SHA-256 and local byte size. Correct the consuming repository's corpus declaration
or materialized bytes before submitting again. Worker replacement cannot repair this binding, and the lab
never substitutes different bytes for a declared hash.

With a shared input store, preparation also sets `LAB_DECLARED_TREES=true` for `describe` and `plan`. A bench may
then declare a directory, such as a MiniZinc include directory, by its files instead of materializing it: the
directory input carries the tree checksum of `BenchInputTrees` (SHA-256 over each file's relative path and SHA-256
in path order) and every file below it is a declared input of the same case and root. Preparation pins such a
corpus directory from the declarations as the directory holding exactly those files, publishes and checks the files
one by one, and needs no local bytes when the store already holds them; solve workers fetch the directory as those
files. A tree checksum that does not match its declared files is a permanent preparation failure like a file
checksum mismatch, and a directory read from the source tree must hold exactly them.
A directory some case names without a checksum is still published from local bytes.

The **Nodes** tab shows the local machine, cloud pools, active nodes, and their allocations. To start a specific
kind of cloud node, select its configured pool by CPU, memory, architecture/SIMD tags, and Spot or on-demand market.
Choose the minimum total nodes to keep in that pool and a duration of 15–60 minutes. Existing nodes count toward
the minimum; requests respect the pool and global vCPU limits. Release a request to return that capacity to
automatic scaling, which retires idle nodes after its normal delay. Additional node shapes need a configured pool.
Each node shows one CPU architecture and primary SIMD profile, such as `x86_64 / AVX-512` or `ARM64 / SME2`.
Detected lower instruction sets remain compatibility capabilities. For AVX2-only placement, require `simd:avx2`
and exclude `simd:avx512`; for NEON-only placement, exclude `simd:sve` and `simd:sme` as well.

`bench.adapterResources=true` requests external GNU time recording of the runtime preflight and SDK `run`
invocation, including CPU of child processes waited for through that invocation. It needs no placement tag: a Linux
worker records with `/usr/bin/time`, and the local Mac with `gtime` from Homebrew's `gnu-time` (without it the job
goes to cloud workers only). Both report the same fields in the same units. A row's arms share a machine, so they stay
comparable; figures recorded on different platforms are not, so do not compare them across rows or jobs.
Verify the effective stored option and accepted receipt before using a measurement. Reference arms use their own recordings.
The case keeps `adapter-resources.txt` and `adapter-resources.json` beside its output directory. The coordinator
projects them as `labAdapterResources` only after checking their accepted artifact hashes and command identity.
Interrupted, missing, malformed or mismatched receipts stay unavailable, with raw partial captures retained.
Adapter measurements and the accepted worker resource receipt are available with the case. An unavailable receipt does not
invalidate an otherwise valid accepted paired row. Adapter CPU claims require complete verified receipts with
matching timer identity and measurement scope. The opaque suite request and case allowances stay fixed.

The receipt records user/system CPU and elapsed seconds at GNU time's 0.01-second resolution. Its maximum
process RSS is the largest individual process value, not simultaneous tree memory. It does not measure detached
or unwaited descendants, the timer observer, planning, builds, worker staging, upload, coordinator work or post-commit checking.
CPU from waited CLI children is included and must not be added again. Post-commit source-checker receipts retain
their separate scopes; their CPU ceilings are limits, not consumed CPU. Whole-job lifecycle costs remain separate.
These child and RSS semantics follow the
[Linux resource-usage contract](https://man7.org/linux/man-pages/man2/getrusage.2.html).

Set `bench.sourceValidation=true` for independent witness checking. A checked witness does not certify
optimality. Only an invalid verdict withdraws the solver claim; unsupported or failed checks leave it unchecked.
`bench.runTimeoutSec` optionally bounds active preparation and execution time; queue time is excluded.
After whole-run expiry, a worker makes one best-effort diagnostic upload of available case results, witnesses,
termination records and resource captures. These files live under
`nomad/diagnostics/<session>/<iteration>-<generation>/`, with a `receipt.json` explicitly marking them unaccepted.
They never populate accepted case records or combine with replacement attempts. Collection is limited to five
seconds, 128 files, 1 MiB per file and 16 MiB total, followed by one five-second request. The receipt marks truncated
files and collection limits. The authenticated failed attempt can publish only within 120 seconds of its deadline
fence; ordinary execution, lease renewal and result acceptance remain fenced. Read retained diagnostics through
`lab files` and `lab fetch`. Missing evidence after abrupt worker loss or a failed upload remains unknown.

## Source and build reuse

A bench manifest may opt into `"sourceHistory": "snapshot"` when its build and tools need only the selected
revision. The coordinator exports its exact files and a shallow Git repository at the original commit ID;
`git rev-parse HEAD`, `git ls-files` and `git show HEAD:path` still work. Ancestors, tags, other branches,
repository hooks and credentials are not exported. With `packedSourceSnapshots` enabled in queue settings,
the verified ZIP contains only shallow Git metadata and objects; a protocol-7 worker checks out the files once
in its private build directory. Enable this setting only after every pinned native launcher and cloud worker
image supports protocol 7. Its default is false; older frozen queue recipes retain the file-based snapshot ZIP.
Omitting the field, or setting `"sourceHistory": "full"`, retains the original history bundle; use that mode
for tools such as `git describe` or builds that inspect ancestors. Profiles retain full history. The source
hint cache separates history bundles, file snapshots and packed snapshots; exports normalize their Git metadata
for stable reuse. Additional declared inputs remain bound to their own checksums and are not source-only hints.

A bench manifest may declare top-level `workspaceInputs`, a nonempty list of portable relative file or directory
paths to copy from the verified build. The manifest itself is included automatically. This asserts that `describe`,
`plan` and `run` need only those paths, generated files and the declared corpus: include installed classpaths,
compiler/runtime assets, source inputs and any scripts or Git metadata they read. Listed paths must exist in the
build. Without the declaration, preparation retains the full built tree. Cold declared builds retain and checksum
the manifest, workspace inputs and all `planInputs`; unrelated checkout and compiler files are detached by rename
and removed in the background. Planner cache identities still cover every `planInputs` path before copying;
limiting the workspace never narrows that identity. A consumer requiring the full checkout rebuilds a retained
cache entry. Existing full cache entries remain reusable, and cache disk accounting covers all retained files.
Solve attempts receive private copies of the resulting snapshot, and source input verification remains enforced.
`LAB_WORKSPACE_CACHE` names a worker-owned sibling directory for bounded adapter metadata shared between fresh
case JVMs. It is outside sealed inputs and removed with the worker session; adapters must still verify cached identities.

During one preparation, repeated compiler/include files reuse checksums only while inode, size, mtime and
ctime remain unchanged on a supported filesystem. Directory membership is walked again for every input;
changed files and unsupported filesystems take the checksum path. Reuse ends with that preparation.
The worker logs `worker selection verification` counters for hashed/reused files and hashed bytes.

Preparation also reuses accepted planner output across jobs. Before running `describe` and `plan`, the worker computes
one selection key per repository arm: the SHA-256 of the worker release, repository, manifest path, the arm's request
(sorted parameters), the corpus transport (shared input store URL, or `local`) and a source identity. The source
identity is the arm's commit unless the manifest declares top-level `planInputs` (relative paths): then it is the
content of the manifest and of every file under those paths, and different commits with the same plan inputs share a
plan. Declaring `planInputs` asserts that the plan is a function of those files, the request and the corpus; include
the planner's own sources. Coordinator selection filters and `bench.frozenCases` apply afterwards and are not keyed.
That content includes files the build generates below a plan input, so a fresh build of an unchanged planner
usually misses. A manifest that also declares `"planIdentity": "committed"` asserts that the plan is a function of
the *committed* content of its `planInputs` (which must then name every source the planner is built from, and no
generated path): the coordinator reads the Git modes and object ids of the manifest and each plan input from its
mirror at admission (a local `git ls-tree`, no build and no network) and sends that identity in the prepare manifest,
so the key is known at submission and every commit that leaves those paths unchanged shares the plan. A plan input the
commit lacks falls back to the built-tree identity. The queue setting `committedSelectionKeys` enables this once every
pinned worker supports protocol 10; the coordinator then logs `nomad selection at admission`, saying whether the
accepted plan is already known and how many cases it holds.
A hit skips `describe`, `plan` and input pinning for that arm. It is used only when its source-root input bytes
still match and its corpus inputs are held by the same shared input store, whose checksums solve workers verify.
When every arm hits, the accepted shared inputs replace corpus publication; otherwise the planning arm's fresh
digests must equal the reused ones. A plan is offered for reuse only when its job's accepted shared inputs hold all its
corpus inputs, so a selection filter that dropped cases, or a worker without a shared input store, leaves nothing to
reuse. The preparation's cache report shows `Bench selection` hits and misses. On a miss, shared-input publication
checks up to eight distinct content hashes concurrently. Presence checks and conditional uploads retry transient
transport failures at most three times per request, checking ownership before each retry; signing and object-store
failures carry separate diagnostics. Metadata requests have a 15-second timeout. Local hashing and uploads keep their checksum checks;
ownership cancellation interrupts pending checks before publication continues.

Cloud bench preparations also reuse accepted builds across jobs and nodes when `reuseAcceptedBuilds` is enabled in
queue settings. The coordinator remembers each accepted cloud preparation's build archive that is held in the regional
store, by build recipe: repository, commit, platform, toolchain, build options and tasks, bench manifest and source
inputs. A later preparation of the same recipe is offered the most recent such archive accepted within the last week.
The worker uses it only when its own build identity (the recipe plus its JDK, platform and Gradle init script) is
equal and the archive is in the regional store, stages it with every byte checked against the accepted bundle, and
reports it as its prepared archive without compiling, archiving or uploading. Its cache report shows a `Build` hit
with reason `reused-accepted`. Plans on a reused workspace are keyed by the plan source the accepting preparation
computed on its complete build, so excluded `planInputs` keep their identity. When a plan made on the reused
workspace names a source-root input the accepted archive lacks, such as one the bench generated under `build/` while
planning, the preparation archives and uploads its own workspace instead, so the solves receive that input. Any other
outcome is an ordinary build.
When an identical build is being prepared for another job on the same platform, a preparation waits for its archive
up to ten minutes before building itself. Enable this setting only after every pinned cloud worker image supports
protocol 9; its default is false and frozen queue recipes keep theirs. Native preparations are unaffected.

Build staging is pinned before background cleanup begins, and cleanup filters unrelated cache entries by
name before reading their metadata. Input/archive quota eviction renames unused entries to tombstones;
background workers delete those trees under one process-owned garbage lock per cache root. Publication
and claims do not wait for that deletion. macOS deletion threads use background disk priority,
restoring the caller policy afterward. Worker startup resumes interrupted tombstones. Pinned inputs
and pending garbage can temporarily exceed the cache target; free-disk admission checks still apply.

Cold JVM builds can stage checksum-pinned official Gradle distributions into the private
dependency home, checking the regional shared input store (`input-blobs/<sha256>`) first
and falling back to the public Gradle release-asset API (publishing verified downloads back
to the regional store best-effort so later cloud nodes avoid internet and NAT traffic). The
configured URL, version, checksum and standard wrapper installer stay authoritative. Unpinned
and custom URLs keep their wrapper download path; unsupported releases also fall back to it.
Downloads check the preparation's remaining budget, publish only verified bytes by atomic rename,
and retain their size, digest and cache reuse in the build output. This needs no worker
shell downloader or credentials. Malformed or unavailable release metadata also falls
back to the wrapper path; a digest or byte mismatch from the release API fails the build.
Worker JVM builds also prepend Google's EU Maven Central mirror
(`https://maven-central-eu.storage-download.googleapis.com/maven2`, overridable or disableable
via `LAB_MAVEN_CENTRAL_MIRROR`) ahead of `mavenCentral()`, routing Maven Central releases over
GCP Private Google Access without Cloud NAT data processing while keeping `mavenCentral()` as
fallback. Tests use fake transfers only, so CI makes no Gradle release requests.

Cold preparation placement respects the node's configured compiler-slot count as well as CPU and memory.
The coordinator places one pending preparation per cloud class at a time and excludes nodes whose preparation
slots are occupied. Other jobs wait before source publication and before starting a charged worker attempt;
their existing spent allowance is preserved. Capacity requests count compiler slots within the existing pool
and physical-vCPU limits. Warm verified builds bypass the compiler gate. Cold compilers use arrival-ordered,
process-owned tickets; cancelled or crashed waiters release their place without leaving a blocking lock file.
Queue and placement time remains part of wall-clock turnaround, observable from job creation through completion.
The whole-run allowance charges active worker attempts, including compiler waits after a claim; time before
a claim is admission time. Moving a wait before admission does not reduce solver work or erase spent attempt time.

## Preparation and worker diagnostics

Preparation diagnostics are provisional observations retained on the attempt before completion. The execution
report and preparation details expose the last snapshot: bounded build stdout/stderr tails, observed child exit
code, the last 16 upload responses (including offsets and retries), resource counters and remaining lease/run time.
Workers report every five seconds and make one best-effort final report before staging cleanup or failure exits.
The final evidence request is bounded to five seconds and the existing lease; it grants no additional work time.
Abrupt node loss can prevent the final snapshot. Missing exit/signal/OOM evidence stays unknown. The coordinator
also retains bounded Nomad task termination evidence in execution events, including for older worker releases.
These receipts do not accept a build, reset failed-attempt costs, or change owner/generation/lease fencing.

`lab execution ID` (`GET /jobs/ID/execution`, authenticated) exposes retained allocation receipts as
`termination`: allocation and node identity, controller `observedAt` (epoch milliseconds), and `task` evidence.
The coordinator fetches the full allocation before replacing a bound solve worker, including when the allocation
list has lost it. Receipts survive controller restarts and Nomad garbage collection. Task evidence contains the
last 32 allowlisted event types, client/desired/task states, exit code, signal, OOM flag and kill/driver/setup error
indicators. Free-form Nomad messages, task configuration and credentials are excluded. `task: null` means no task
evidence was available; null exit/signal/OOM fields remain unknown. Historical sessions without a receipt have
no termination evidence. Diagnose these infrastructure losses separately from solver performance; the whole unfinished
paired row is still replaced together, with failed-attempt costs retained.

Workers also write two bounded `worker-lifecycle-v1` JSON receipts to their uploaded console at
`nomad/workers/<session>.log`: registration and retirement. They require no attempt owner, so a preparation
that exits before its first claim still records whether the coordinator returned no work, an admission wait
expired, the worker was fenced, or a provider interruption was observed. Available resource counters retain
their cumulative lower-bound scope; missing counters remain unknown. The receipts contain fixed reason codes,
not exception messages, commands or credentials. Read them with `lab files` and `lab fetch`. Abrupt process or
node loss can prevent delivery of the final receipt.

Repository-specific recipes and named workload sets live with their consumers. Before removing a legacy
schedule, translate its recipe using the owning repository tools and verify a bounded capture. The generic lab
has no implicit solver executable, build layout, corpus selections or JVM profile classpath.

## Source checking

Source validation uses the official XCSP3 checker, Dolmen for SMT-LIB models, VeriPB for OPB and WCNF points and the
lab's complete DIMACS SAT evaluator. MiniZinc, MPS and WBO retain native results without a lab point check. Native
optimization completion counts without an independent assignment receipt; checker rejection and checked
counterexamples still withdraw claims. Assignment validity and native completion are separate evidence.
See [Independent source checking](source-checking.md) for qualification and supported checker boundaries.
When source validation was requested for a format without a registered checker, the job page says which formats
are unavailable. This is a normal result; requesting validation does not require a checker for every format.

`lab recheck <job>` accounts for every completed saved case. Its `recheck.json` and job page list each outcome,
including unsupported formats and failures to read or check a retained record. `checked` counts replacement
receipts, while `states` counts all outcomes; unsupported cases keep any historical receipt. No solver runs.

DIMACS SAT points use the independent complete original-coordinate policy documented in
[Independent source checking](source-checking.md#original-dimacs-sat-points). Ordinary requested checks and
ended-case rechecks share the production registry.

## Retained artifacts

File listings and downloads use accepted artifact names and content hashes. Names differing only in case remain
separate on a coordinator with a case-insensitive filesystem; its physical job directory is a projection rather
than the artifact inventory. Full accepted downloads include their SHA-256 as an ETag. A blob still draining from
the result journal may have unknown listed size; a matching local projection can serve it, while missing or corrupt
bytes return an unavailable response. Existing authentication, job scoping, safe paths and trim policy still apply.
Trimmed jobs retain their designated logs and records without making raw artifacts downloadable again.

Complete inventories are prepared and validated in the background. The default file-list request waits at most
one second, returning `503` with `Retry-After` while work is pending. Explicit fetches can use
`GET /jobs/<id>/files?waitSec=30` to suspend for up to 30 seconds on that request's fresh validation. The maintained
client opts into this wait with a longer transport timeout and bounded retries, so validation that finishes between
short polls remains deliverable. Timeouts and disconnected callers do not cancel the shared inventory work.
Reads that remain blocked beyond the selected wait still return unavailable; this does not serve an older snapshot
without checking accepted version, status, trim, terminal logs and storage availability.

An inventory `503` includes bounded cached progress in the existing JSON `detail` string: waiting/busy/failed state,
current phase and elapsed time, last safe failure category and phase, retry delay, and retained-snapshot age/staleness.
The detail contains no file names, paths or exception text. `currentValidated=false` means a retained snapshot is not
proof that this unavailable request passed validation. Reading these diagnostics does not probe storage or start
another refresh; a new successful request still returns the complete ordinary inventory array.

## Scheduled sweeps and regressions

Use scheduled sweeps and automatic confirmations to find issues and select cases for investigation. For a solver
change, use only accepted paired results from a [fresh baseline and candidate job](#run-a-paired-experiment).

Schedules run repository-owned recipes when their configured ref advances. The **Regression** tab shows the
completed history, with case outcomes and confirmed transitions. Use `deploy/lab trend <schedule-name>` for
JSON. The dashboard starts with the current recipe's series. Use **show them** to inspect earlier series.

Solver sweeps require matching logical controls, source bytes, seed and repeat to nominate a regression.
The lab queues a bounded confirmation on the relevant workloads with fresh solves of both revisions. Each
confirmation row runs both arms on one worker attempt. Confirmations use the sweeps' retained preparation and
respect their placement and source-checking policy. The job page shows the confirmed transitions.

Bench adapters can opt in to timing and correctness regressions with `regressionPolicy=metric-v1`.
Timing graphs show each engine against the first complete result for that workload and control series.
The case table also shows historical targets based on earlier comparable runs. Missing, failed, skipped,
and instrumented results do not set timing targets. A changed case or measurement control starts a new series.
See the [bench adapter contract](../lab-bench/README.md#scheduled-regressions) for the case and result fields.

`deploy/lab schedules --json` lists saved recipes. `deploy/lab reschedule <id> <experiment.json>` updates one
while preserving its ID and job history. `deploy/lab rename-schedule <id> <name>` also preserves cadence and
the last revision. The [Klause sweep recipe](../deploy/schedules/klause-sweep.json) selects the repository's
`sweep-v2` roster and runs on the native Mac one case at a time.

## Corpus catalog metadata

Fetch an existing catalog index over authenticated HTTP before selecting inputs:

```sh
deploy/lab corpus-index pb-comp-2024 > pb24-index.json
deploy/lab corpus-index pb-comp-2025 > pb25-index.json
jq -r '.files[] | [.path, .sha256, .bytes] | @tsv' pb24-index.json
```

The general endpoint is `GET /corpus/indexes/{collection}`; it uses the same HTTP Basic
password as every lab call. Collection IDs contain letters, digits, `.`, `_` and `-`, start
with a letter or digit, and have at most 200 characters. There is no PB-specific allowlist.
An HTTP 200 response is versioned JSON:

```json
{
  "version": 1,
  "collection": "pb-comp-2024",
  "files": [
    {"path": "PB24/family/example.opb.xz", "sha256": "<64 lowercase hex digits>", "bytes": 123}
  ]
}
```

This example illustrates the schema, not an actual catalog member. `collection` and the
collection-relative `path` identify a stored source; `sha256` and `bytes` bind its exact
stored bytes, including compression. A `.xz` or `.zst` member's checksum describes the
packed file, not its decompressed contents. PB24 and PB25 use collection IDs `pb-comp-2024`
and `pb-comp-2025`; their source paths retain the `PB24/` and `PB25/` prefixes. Adapters own
upstream provenance, normalization and any separate identity for materialized plain sources.

Select members from this metadata, then declare only the selected corpus paths and hashes
with the existing Bench SDK `BenchInput`/declared-input protocol. A corpus path includes
its collection prefix, for example `pb-comp-2024/PB24/family/example.opb.xz`. The lab resolves
declared bytes through its existing shared input store and verifies them at execution.
An index alone does not guarantee that every member has been published as an individual
input blob; ordinary preparation must materialize/publish a selected input that is missing
there. The index request never falls back to a complete pack download or generates metadata.
Capture and commit metadata before running a planner: `plan` and `describe` remain offline.

### Publishing exposed corpus inputs

For generated or already-exposed collections with no custody restriction, publish zstd-compressed
inputs and an immutable collection index directly through the authenticated client:

```sh
deploy/lab publish my-cohort ./staged-zst-dir > publish-receipt.json
deploy/lab corpus-index my-cohort > my-cohort-index.json
```

`deploy/lab publish <collection> <dir>` hashes every `.zst` file under `<dir>`, uploads each unique
blob to `PUT /corpus/blobs/{sha256}`, and publishes the catalog to `PUT /corpus/indexes/{collection}`.
The server rejects any blob whose bytes do not hash to its URL or do not decode as valid zstd,
refuses to overwrite an existing collection index (`409 Conflict`), and reads back every stored blob
and the published catalog before returning verified stored/decoded hashes and byte counts. Reserved
sources continue to use the reviewed custody procedure.

HTTP 404 with `{"error":"no published corpus index for <collection>"}` means the configured
backend has no index. Invalid collection IDs return 400. Storage, signing, authorization,
transport, malformed-index and unsupported-version failures return 503, rather than an empty
catalog or 404. Lab password failures retain 401/429. The client exits 0 on success, 3 only
for that explicit missing-index response, 2 for bad arguments, and 1 for HTTP/transport
failures (including an older server's bare route-not-found 404). A non-JSON success also
fails. Inspect stderr; do not interpret every failure as an empty collection.

The API service reads `<collection>.index.tar` (one `index.json`, at most 256 MiB) from
`LAB_CORPUS_MIRROR`, or from `LAB_SHARED_INPUT_URL/corpus-packs` when no mirror is set.
With `LAB_SHARED_INPUT_SIGNER`, the service obtains a short-lived GET capability for
`corpus-packs/<collection>.index.tar`; without it the mirror must permit direct HTTPS reads.
Only metadata crosses this route, and credentials and signed URLs stay on the service.
When neither remote setting is present, the service reads the existing
`$LAB_SHARED_INPUT_ROOT/.index/<collection>.json`, falling back to
`$LAB_CORPUS/.index/<collection>.json`. A missing or unreadable local root is 503.
Operators must configure these settings on the API service as well as the workers.
This route reads existing sidecars; publication remains the adapter's responsibility.
