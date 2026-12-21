# Cloud capacity modules

OpenTofu modules and host scripts for disposable Linux Spot workers that join the Mac's Nomad server:
`aws/` (one pool, plus the regional input store scripts), `aws-fleet/` (one pool per instruction-set profile),
`gcp/` (one GCP pool), `gcp-fleet/` (multi-pool GCP fleet with shared read-only adapter/build identities, independent per-pool scaler identities, and optional VPC/Cloud NAT),
`hetzner/` (Hetzner Cloud outbound-only firewall, optional private network, host bootstrap/bake scripts and independent expiry watchdog for self-scaling EU shared pools),
`common/` (image bake, bootstrap and interruption scripts shared by all providers),
`tests/` (bash tests against stubs) and `validate.sh` (offline format/schema check). The renewal and expiry
functions they deploy are built from the `lab-capacity` module.

## Regional input cache

`aws/input-store.sh` reconnects an existing corpus bucket to an S3 **gateway** endpoint in the workers' region and
route tables. It preserves existing bucket policy statements and data, records a rollback receipt and grants
credential-free reads only through that endpoint. Writes use short-lived signed URLs and conditional creation
of new input blobs and corpus packs. Run it with
`--bucket`, `--region`, `--vpc`, repeated `--route-table`, `--native-user` and `--receipt`; it needs jq and the AWS
CLI, and uses the CLI's credentials (environment, profile or `aws login`). Each run rewrites the receipt with the policy
it replaced, so give a rerun a new receipt path to keep the first. Keep S3 public-access
blocking enabled. Verify unsigned reads fail outside the VPC and work from a Spot worker. Do not route these reads
through the Mac, a NAT gateway, another region or an interface endpoint. S3 storage and requests remain billable;
direct S3-to-EC2 transfer within the same region has no data-transfer charge.

`eignex-lab input-signer --config FILE` is an optional loopback-only native signing service. Its JSON configuration
selects `provider` (`s3`, default, or `gcs`), `bucket` and optional `port` (8093): for S3 it names `region` and
`profile` (resolved from `~/.aws/credentials`, `~/.aws/config`, `credential_process`, STS `role_arn`, or `aws login`);
for GCS it names `serviceAccount` and signs V4 XML API URLs (`GOOG4-RSA-SHA256`) through IAM Credentials `signBlob`
using Application Default Credentials with no private key file. The signer
returns five-minute URLs, never corpus bytes, and only signs input reads or conditional writes under a SHA-256 content
key or a corpus-pack key. It never distributes provider credentials. Configure native workers/coordinator with
`LAB_SHARED_INPUT_SIGNER=http://127.0.0.1:8093/`. `nomad/native-services.sh` accepts an optional `inputSigner` containing
an absolute `config` path and runs the signer from `labLauncher`, independent of Nomad and lab restarts: an update
leaves it on the release it started on, and `--install` restarts it only when its plist changed.

Cloud preparations obtain upload URLs through their authenticated, leased worker API session. An attempt-scoped
loopback relay lets consumer cache publishers request the same capabilities without receiving the worker token.
The coordinator signs metadata only; native and cloud uploads send bytes directly to the regional store.

Cloud preparations keep their build archives there too, under `build-blobs/<sha256>`, and cloud solves read them over
the gateway endpoint, so a build never crosses the internet. The coordinator checks such an archive by its content
hash and fetches it only when it reads one itself; source checks stage their files from its own source archive of the
same commit. Native preparations keep uploading to the coordinator. `input-store.sh` grants the prefix and adds a
lifecycle rule expiring it after one day, keeping the bucket's other rules: a job from earlier days cannot be replayed
from its stored build, and build reuse rebuilds instead.

Cloud solves may keep large outputs there as well, under `result-blobs/<sha256>` (see `deploy/nomad/README.md`). The
coordinator signs the conditional PUT, HEAD and GET of that prefix through the loopback signer, so the signer and the
native user's policy allow `result-blobs/`; cloud workers never read it. `input-store.sh` grants it and expires the
prefix after 30 days; expired outputs stay listed and read as unavailable. A signer older than
the prefix refuses the key, and workers then keep sending those outputs to the coordinator.

AWS networking and signing are deployment adapters. Portable workers use an HTTPS store and paths/checksums;
cloud workers outside the store's VPC (such as GCP workers sharing the AWS S3 input store) set
`LAB_SHARED_INPUT_SIGNED_READS=true` in their queue target environment so `HEAD`/`GET` reads of `corpus/`,
`corpus-packs/`, `input-blobs/` and `build-blobs/` request short-lived signed URLs through their leased worker session
(`result-blobs/` remains coordinator-only). Another provider can also supply its own regional routing/signing adapter.

Apply a module only after reviewing a real plan with the intended account, private routing, instance quota, images
and secrets. There are no provider credentials in an experiment, portable worker, manifest, or shared
Kotlin execution code. Provider APIs are called only by the Mac inventory adapters and the independent cloud
functions, both from the `lab-capacity` module over JDK HTTP (SigV4 on AWS, OAuth on GCP), with no provider SDK; the
host bootstrap and interruption scripts call the providers' metadata and secret APIs with curl.

## Capacity functions

The renewal and expiry functions are Kotlin (`lab-capacity`, `com.eignex.lab.cloud`) on the providers' `java21`
runtimes, and verify grants with the same `CapacityGrants` code the coordinator signs them with.
`./gradlew :lab-capacity:capacityFunctions` packages them reproducibly into `build/capacity-functions/`:
`aws-capacity-functions.zip` (Lambda's `lib/` layout) and `gcp-capacity-functions.zip` (one self-contained jar for
the Cloud Functions Java buildpack). Build them from the commit being applied before `tofu plan`; the modules read
them from this checkout's `build/capacity-functions/`, or from the path in their `functions_package` variable, and
change the functions only when the package's hash changes. Each function has 512 MB and the client compiler alone
(`JAVA_TOOL_OPTIONS`). A cold JVM loads the code and makes its first TLS request in 0.7 seconds on a desktop; expect
a few seconds on a 512 MB function, well inside the 60-second timeout. The Mac adapter allows a renewal invocation
30 seconds, and its ten-second renewals keep the renewal functions warm.

## AWS Spot

For a fleet of instruction-set profiles, use `deploy/nomad/capacity-architectures.example.json` and the
`aws-fleet/` module. The AWS shape choices are C5a for AVX2, M7i for AVX-512, M6g for NEON, M7g for SVE, and
M8g for SVE2. The [small-pool catalogue](aws-fleet/small-pools.json) adds separate 8-GiB pools for each profile:
2 vCPUs for AVX-512, NEON, SVE and SVE2, and 4 vCPUs for AVX2 (C5a). Keep each size in its own node class and Auto Scaling Group: mixing sizes
inside a homogeneous pool would invalidate bootstrap validation, CPU quota conversion and global vCPU accounting.
Same-size Spot alternatives are supported through the fleet module's `spot_instance_types` field.
Availability, actual host features, and Nomad usable CPU must be verified in the chosen region.
Each pool starts at zero and has its own immutable architecture-compatible AMI and worker image, purchasing
group, renewable lease, and independent expiry. Existing pools can remain in their existing state; the fleet
module manages only additional pools and adds their exact adapter/scaler policies to the existing control roles.
The shared collector's vCPU budget applies across all pools, rather than separately to each architecture.
Fleet scaler permissions combine the exact pool group ARNs in one managed policy, preserving each action and
condition while avoiding AWS's aggregate inline-policy size limit as profiles and sizes are added.

For each catalogue entry, inherit its source pool's pinned AMI, worker image, architecture, required features and
CPU family (`cpu_family`, unless the entry's Spot alternatives span families, as `general-small-spot`'s do);
set the smaller shape, node class, CPU and memory values explicitly. Add the pool to capacity settings, adapter
inventory, Autoscaler targets and queue templates together. Use a conservative memory reserve (at least 1536 MiB
for an 8-GiB node), then verify the actual Nomad memory before admitting work. The queue reuses compatible running
capacity first and otherwise prefers larger compatible nodes so workers share host and build overhead. The capacity
policy uses smaller pools when larger pools exceed its remaining vCPU quota or pool limits. Bound allocations keep
their existing placement; every new pool starts at zero and remains Spot-only under the same global vCPU ceiling.

Use `aws/adapter-fleet.example.json` to publish all AWS pools as one inventory. A missing pool prevents publishing
a partial fresh inventory. Renewals use an independent signed grant for each pool, and one failed renewal does
not prevent attempts for other pools. Supply one Autoscaler target for every pool. ARM64 and x86_64 templates
must pin their corresponding image digest; all pools on the same OS/CPU architecture share the same worker image.

`aws/` creates one homogeneous zero-sized Auto Scaling Group, a pinned launch template, separate worker/scaler/
adapter identities, capacity lease storage, a renewal Lambda, and an independent expiry Lambda scheduled every
five minutes. Expiry checks the clock after reading the lease and claims the same pool row conditionally before
changing capacity or terminating instances. If expiry claims the row first, renewal can retry after expiry finishes
or its two-minute claim expires. When migrating from unconditional renewal, temporarily disable the affected
EventBridge expiry rules and drain running expiry invocations and queued asynchronous retries. Apply only the
renewal functions and expiry role policies first. After the renewals report `LastUpdateStatus=Successful`, allow
another full 60-second invocation window before applying the expiry functions. Re-enable the rules after verifying
both function versions.
`market` defaults to `spot`. For automatic shortage recovery, provision an equivalent `on-demand` pool
and set the Spot capacity pool's `onDemandFallback` to its ID, as described in the Nomad runbook. The fleet module
accepts a `market` per pool; a separate fleet may use `fleet_name = "fallback"` to share the existing adapter/scaler
roles without colliding with their managed policies. Keep its AMI, shape, node capabilities and worker image identical
to the Spot counterpart and omit `spot_instance_types`. Every fallback pool starts at zero and shares the collector's
global vCPU ceiling. The module's finite pool size must fit its vCPU budget.
Account Spot/on-demand vCPU quotas remain the final provider backstop, including booting/terminating overlap;
set the shared collector's overall `maxVcpus` and pool limits consistently with them.

1. Bake a Linux image with Docker, iptables, curl 8 or newer, jq and any private network client; the host scripts
   need no Python or cloud SDK (`aws/bootstrap-aws.sh` signs its Secrets Manager request with `curl --aws-sigv4`
   and the instance role's IMDSv2 credentials). From this checkout, run `LAB_WORKER_IMAGE=REGISTRY/WORKER@sha256:DIGEST sudo -E bash
   deploy/infra/common/bake.sh` on the builder, which also needs unzip. Build the portable worker with `deploy/nomad/worker.Dockerfile`
   first. Record the base image ID, package lock, OCI digest, architecture, Nomad version and toolchain, then
   publish a new immutable AMI. Do not bake credentials or running lab state into it. This recipe installs
   checksum-pinned Nomad and pre-pulls the immutable OCI image; it does not create billable image builders.
2. Put host-only client identity in an existing Secrets Manager secret: JSON keys `ca`, `certificate`,
   `privateKey`, optional `bindAddress`, and optional `networkCommand` (an absolute executable argv for private
   network join). The client cert must belong to the same Nomad CA. The role receives access only to this secret.
   No server CA signing key, management ACL, provider control key or capacity signing key belongs here.
3. Put the exact trimmed contents of the coordinator's private capacity token file into a **different** existing
   secret, accessible only to the cloud renewal function. The module references secret ARNs and never reads
   their values into Terraform state or user data. Use provider-managed encryption, or add narrowly scoped KMS
   decrypt permission if your secrets use a customer-managed key.
4. Copy `aws/terraform.tfvars.example` outside version control; supply pinned IDs and a private subnet/security
   group. Workers need only outbound access: the Mac's Nomad RPC at `lab.eignex.com:4647` (the home router
   forwards it; mutual TLS and ACLs guard it, and the server advertises the home address), the worker API at
   `https://lab.eignex.com/worker/v1`, artifact/registry access, DNS, Secrets Manager and time synchronization.
   Nothing in AWS runs between jobs, and no inbound SSH execution or public worker address is required. Run `tofu init`, `tofu plan`, review, then `tofu apply` in `aws/`.
5. Copy `aws/adapter.example.json` (or `adapter-fleet.example.json`) into the lab's private configuration. Configure
   its AWS `profile` to assume `adapter_role_arn`: a `role_arn` with a `source_profile` is assumed through STS, and an
   SSO or `aws login` profile is resolved by `aws configure export-credentials` (the AWS CLI on the service's PATH).
   Run `eignex-lab capacity-adapter aws CONFIG` as a supervised independent Mac service: give `nomad/native-services.sh`
   a `capacityAdapter` of `{"launcher": "…/releases/RELEASE/bin/eignex-lab", "provider": "aws", "config": "…"}`. It
   runs as the `com.eignex.lab.capacity-adapter` launchd service from that immutable release with a small JVM and no lab configuration, and
   `--install` restarts it only when its launcher or configuration path changes. `capacity-adapter aws CONFIG
   --once` publishes and renews once and exits 1 on failure. Point the coordinator capacity settings at the resulting
   inventory file.
6. Use `bash deploy/nomad/autoscaler.sh SETTINGS CAPACITY_SETTINGS PRIVATE_OUTPUT --install-runtime` to render private
   policies and install checksum-pinned Autoscaler 0.6.0. Run it as a supervised Mac service assuming
   `scaler_role_arn`: give `nomad/native-services.sh` an `autoscaler` of `{"binary": "PRIVATE_OUTPUT/nomad-autoscaler-0.6.0",
   "config": "PRIVATE_OUTPUT/agent.json", "restartFile": "PRIVATE_OUTPUT/restart", "awaitHosts":
   ["sts.REGION.amazonaws.com", "autoscaling.REGION.amazonaws.com"], "environment": {"AWS_PROFILE": "lab-nomad-scaler",
   "AWS_REGION": "REGION", "AWS_SDK_LOAD_CONFIG": "1"}}`. It runs as the `com.eignex.lab.autoscaler` launchd service,
   starts only once `awaitHosts` resolve (after a boot the network comes up later, and the Autoscaler never retries a
   policy whose first provider call failed), and restarts when `restartFile` appears; set the coordinator's
   `capacity.scalerRestartFile` to the same file so a pool whose size is not applied restarts it. The profile
   uses the SDK's standard credential chain; no long-lived keys belong in generated policy or worker environment.
   Give it a dedicated ACL using `deploy/nomad/autoscaler-policy.hcl`, mTLS, and the private collector endpoint.
   Policies use fresh instantaneous demand, fail on query errors, grow from zero, and select only empty nodes for
   voluntary removal. Configure one independent target per capacity pool; GCP uses `gce-mig` instead of `aws-asg`.
7. Cloud job templates must use `statusHostVolume: "lab-status"`. This mounts only the read-only interruption
   marker directory and sets `LAB_WORKER_DRAIN_FILE`. The host adapter detects Spot interruption, writes the marker,
   then stops its Nomad client with a 60-second drain deadline. Abrupt disappearance still uses durable fencing
   and whole-iteration replacement. Workloads cannot access host cloud credentials, the Docker socket or host TLS;
   IMDSv2 hop limit one and host `DOCKER-USER` rules block container metadata HTTP access. Keep host networking off.

The adapter publishes inventory before requesting a signed grant from `/capacity/grant/POOL`. The coordinator
requires healthy volumes and provider/Nomad observations no older than 30 seconds. The cloud function verifies
HMAC, pool, finite maximum and timestamp using its own clock; stale metrics cannot renew capacity. Only the cloud
function can reopen the group's maximum. The autoscaler can change desired capacity but cannot change minimum or
maximum. Its tagging permission is limited to the pinned plugin's lifecycle phase keys, so it cannot alter the
lab ownership tags that independent expiry verifies. After 30 minutes without renewal, expiry first sets **min/desired/max to zero**, then removes remaining
exactly tagged lab workers. Detection is within 35 minutes plus provider execution/termination latency. A six-hour
host watchdog is a secondary bound; it does not replace expiry because an ASG replaces independently stopped hosts.

AWS startup recovery uses the provider's actual instance launch time. After fifteen minutes without Nomad
registration, the collector records a replacement intent, keeps its existing target as `REPLACING`, and rechecks
all Nomad node identities before signing an exact-instance replacement grant. The renewal function verifies the
owned group, unprotected membership, launch timestamp, ownership tags and grant freshness, then uses the normal
ASG replacement operation without decrementing or increasing desired capacity. A registration observed before
signing prevents removal. A first join racing an already issued grant uses the same unfinished-row recovery and
cost retention as ordinary Spot loss. Registered workers and workloads are not otherwise retired by this policy.

The separate durable `capacity-startup-state.json` records successful ready identities and replacement
authorizations across controller restarts. Each instance and launch timestamp spends one authorization,
independent of HTTP/provider retries. Three distinct authorizations without a newly successful ready boot open
the pool's circuit: further replacements and target growth stop, while existing ready capacity remains usable.
An old healthy neighbor does not repeatedly reset the circuit. Provider-managed replacement and the emergency
host lifetime remain separate finite-capacity safeguards; the circuit does not terminate healthy workers or
reset jobs, claims, deadlines, accepted work or accumulated costs.

Ordinary grants are schema 1; action grants (startup replacement) are schema 2, so a function that does not know
the action rejects it instead of ignoring it. Inventory without launch metadata cannot authorize startup removal.
GCP renewal rejects startup actions. Host images arm the six-hour lifetime timer before secret retrieval or
bootstrap prechecks. The AWS user data calls `/opt/eignex-lab/bootstrap-aws.sh` and the GCP startup script
`/opt/eignex-lab/bootstrap-gcp.sh`; bake the image and apply the template from the same checkout.

The image bootstrap checks the actual vCPU count, available memory, architecture and common SIMD flags before
enabling the client. It publishes the CPU family `node-capabilities.sh` derives (the `cpu:<family>` tag in
[usage](../../docs/runs.md#optional-controls)) as node meta `lab_cpu_family`, empty for a CPU it does not know. A pool
whose capacity and queue settings declare a `cpu:` tag sets its module's `cpu_family` (in `aws-fleet/`, the pool's
`cpu_family`) to the same family, and bootstrap then refuses a host that reports another or none. Leave it unset for a
pool whose Spot alternatives span families. The probe and bootstrap are baked into the image: an image baked before
the family probe ignores `cpu_family` and publishes no family until the pool's AMI is rebaked. Templates provide an
initial `attr.cpu.usablecompute` calibration. The coordinator reads
ready, eligible clients and recalibrates the Nomad CPU request and exact frequency constraint together for each
compatible shape. Architecture, vCPU count and memory remain pool requirements; GHz can vary among Spot choices.
Blocked, unallocated sessions can be replaced with another shape's calibration without changing frozen inputs,
worker releases or vCPU budgets. Bound allocations remain untouched. Conversion preserves Docker's actual hard
vCPU ceiling. The default host CPU reserve
is 2000 MHz and memory reserve is 1024 MiB; keep the policy's additional resource reserve consistent. Changing image,
instance type, reserve, architecture or toolchain creates a new pool calibration and execution provenance.

Generated autoscaler files contain private ACL/capacity credentials (directory 0700, files 0600). Keep them outside
Git and exported artifacts. Normal lab updates must not restart Nomad agents or active worker allocations. A control
host restart should independently restart the inventory adapter, collector and autoscaler. Expiry requires none of
them. Configure the expiry error alarm's SNS topic and verify notification delivery before production use.

## Validation and live gates

`./gradlew :lab-capacity:check` tests grant freshness, ownership, startup recovery, expiry ordering and the provider
wire (SigV4 test-suite signatures, query/JSON/REST shapes and errors) and checks the function packages hold their
Java 21 handlers. `CapacityAdapterTest` and `AwsCapacityAdapterTest` test the inventory adapters' boot accounting,
launch times, publication and independent renewals. `bash deploy/infra/tests/test_host_scripts.sh` tests host bootstrap rejection, the rendered Nomad
client, secret handling and interruption draining against stubs. `bash deploy/infra/validate.sh` installs a checksum-pinned OpenTofu on
Linux amd64 and checks formatting/schema without account credentials or applying changes. Provider schemas and
lock files are pinned. These checks cannot establish actual IAM authorization, Spot availability or time-to-delete.

Before rolling out a new provider, account or pool shape, run a real cloud-only canary from zero, record CPU/memory enforcement, co-locate multiple fitting
experiments, revoke a worker after the first arm, and verify all unfinished arms rerun together. Observe no-capacity
and quota failures in the collector report. Let an empty worker retire without affecting busy neighbors. Finally
stop the Mac and autoscaler for longer than the lease: verify min/desired/max reach zero, all tagged workers and
auto-delete disks disappear, and **no replacement appears**. Attempt stale autoscaler growth and renewal with an
old grant; both must fail. Restart control services and verify only fresh reconciliation reopens capacity. Retain
account/pool IDs, timestamps, grants with signatures redacted, cloud audit events and allocation provenance as gate
evidence.

## GCP Spot and multi-provider fleets

`gcp/` implements the same inventory, fresh signed grant, 30-minute renewable lease, five-minute cloud expiry,
private host bootstrap and interruption obligations using a zonal managed instance group (`market` defaults to `spot`;
`on-demand` is also supported for Spot fallback pools). `gcp-fleet/` manages several GCP pools together with one shared
read-only adapter service account, independent per-pool scaler service accounts (so an active pool's lease never
authorizes resizing an expired pool), one shared function build bucket/repository, and an optional
private VPC with Private Google Access and Cloud NAT (`create_network = true`). The worker image, manifest, resource
budgets, artifact protocol and shared execution code do not change. Copy `gcp/terraform.tfvars.example` (one pool) or
`gcp-fleet/terraform.tfvars.example` and `gcp-fleet/adapter-fleet.example.json` (fleet), supply the actual module outputs,
and add `gce-mig` targets to the Autoscaler configuration (a single Autoscaler accepts both `aws-asg` and `gce-mig`
targets; include `compute.googleapis.com` in `autoscaler.awaitHosts`). Spot groups start at zero with opportunistic
updates and no surge, delete preempted VMs and their boot disks, and report `ZONE_RESOURCE_POOL_EXHAUSTED*` failures as
`UnfulfillableCapacity` so `SpotFallback` shifts work to other GCP zones, AWS Spot pools or a configured on-demand
fallback. Private VMs have no external address: either let `gcp-fleet/` create the VPC and Cloud NAT or supply an
existing private subnetwork with outbound routing to `lab.eignex.com:4647`, `https://lab.eignex.com/worker/v1`, the
worker registry and Secret Manager.

Use a **dedicated GCP project**, with finite Spot/preemptible CPU and regional machine-family quotas matching the
intended aggregate `maxVcpus`. The module validates each pool's `maxNodes * vcpus` against its budget; MIG itself has
no ASG-style hard maximum. Verify the actual project quotas and denial of an oversized resize before rollout.
A dedicated project also bounds the project-level Compute/IAM permissions needed by this reference adapter;
managed groups do not support the resource-name IAM restriction that would scope these operations like AWS ASGs.

The scaler's custom resize role is conditional on `request.time`. It starts with no resize binding, and only the
cloud renewal function creates and advances its dedicated conditional binding to cloud time plus 30 minutes after
verifying a fresh signed coordinator grant.
The function reads IAM policy version 3, validates the binding before extending the GCS lease, changes only the exact
dedicated scaler binding, and preserves its etag and all unrelated bindings. The Mac adapter can invoke the function and read inventory; it cannot edit IAM, read
the signing key, or renew a lease directly. The scaler cannot alter its own binding. The independent expiry
function resizes the managed group to zero after the lease expires; natural IAM deadline expiry also prevents a
stale scaler reopening it. Detection is within 35 minutes plus IAM propagation, scheduler and termination latency.

The cloud renewal identity necessarily has project `getIamPolicy`/`setIamPolicy`: this is administrative code in
the dedicated lab project. Review it and restrict deployment access. Never give that role to the Mac, worker or
scaler. Do not grant these service accounts additional inherited resize permissions that bypass the lease. The
module creates separate worker, adapter, scaler, renewal, expiry, scheduler and build service accounts and creates
no private service-account keys. Only host bootstrap reads the bootstrap secret; only renewal reads the separate
capacity signing secret. Cloud Run functions require dedicated authenticated invokers, with no `allUsers` grant.

Use ADC and service-account impersonation for Mac control: run the adapter as `eignex-lab capacity-adapter gcp
CONFIG` from `gcp/adapter.example.json` or `gcp-fleet/adapter-fleet.example.json` (idle zero-sized pools with verified
zero-demand grants skip renewal invocations, matching AWS). To run AWS and GCP adapters side by side on the Mac, add a
`capacityAdapters` entry (`[{"name": "gcp", "launcher": "...", "provider": "gcp", "config": "..."}]`) in
`native-services.json`, add the GCP inventory path to the coordinator's `capacity.inventoryFiles`, set
`LAB_SHARED_INPUT_SIGNED_READS=true` on GCP queue targets that read the AWS input store, and set `hourlyUsd` on each
pool so the collector ranks providers by cost. The adapter reads gcloud's application default credentials (an
`authorized_user`, or an `impersonated_service_account` over one; federated `external_account` files are not supported)
and impersonates the adapter's `serviceAccount`, which you copy from the output, for access and invoker identity tokens.
With a `contract`, also set each pool's `MAX_NODES`. For Autoscaler, generate an impersonated
ADC configuration for each pool's scaler service account (from `pools[ID].scaler_service_account`, for example
`gcloud auth application-default login --impersonate-service-account=SCALER_EMAIL`) and reference that trusted private
credential configuration in that pool target's `credentials` option; do not download a service-account key. Keep adapter
and per-pool scaler identities distinct. The
module grants the configured `control_member` token creation only on those two accounts. Native Mac services
need no GCP credentials. Build the same base Linux image with `common/bake.sh` and publish a named immutable GCE
image before applying the module. Function image builds use a separate build account/repository, unrelated to
the experiment worker registry. Enable Cloud Monitoring alerting for function/scheduler failures and verify its
notification route before production use.

Repeat the AWS live gates on GCP Spot using the **identical experiment and immutable worker digest**. Record the
preemption/loss recovery, pairing, idle retirement, and Mac-offline zero target/no replacements. Attempt a resize
with the stale scaler identity after its IAM deadline and verify denial, even with an otherwise valid OAuth token.
Verify source/build artifacts, CPU/memory observations and output projection are unchanged apart from execution
provenance. A validated module or a generic Linux Docker smoke run does not satisfy this second-provider gate.

### Regional input cost audit

`aws/audit-inputs.sh` reads bucket region, gateway endpoint state, every observed worker's subnet routing,
plus daily account-level S3 and Data Transfer billing. It does not read or copy object bodies, enable paid
request metrics, or modify infrastructure. Use an operations identity with EC2/S3 describe and Cost Explorer
read access; workers and the input signer do not need billing permissions. For example:

```sh
bash deploy/infra/aws/audit-inputs.sh \
  --bucket BUCKET --region REGION --endpoint vpce-ID \
  --start YYYY-MM-DD --end YYYY-MM-DD --output input-cost-audit.json
```

The end date is exclusive. It needs jq and uses the AWS CLI's own credentials (environment, profile or
`aws login`). It writes the full report to `--output`
(mode 0600), prints it without billing, and exits 1 unless the endpoint is valid and every observed worker routes
through it. Billing is account-wide and delayed; empty recent days or a window with no workers cannot prove
steady-state cache savings. Inspect usage types and estimated-day flags before attributing costs to the lab.

Small-node bootstrap checks use a separate OS-visible memory baseline (`bootstrap_memory_mib`), because baked
kernels can reserve a significant fixed amount of an 8-GiB machine’s RAM. Nominal `memory_mib` still describes
the homogeneous cloud shape. Never assume that all of it is schedulable: measure Nomad’s node memory minus its
host reserve and set the capacity pool reserve and queue memory ceiling to fit that measured value.

## Hetzner Cloud

`hetzner/` provisions an outbound-only `hcloud_firewall` (TCP 443, TCP 4647, DNS 53, NTP 123; zero inbound rules),
optional private networking, and pool metadata for disposable Hetzner Cloud workers (such as EU Cost-Optimized `cx43` /
`cx53` in `hel1` / `fsn1`, or `cax31` / `cax41` ARM64 when in stock). Because Hetzner Cloud has no managed instance
groups, Cloud Functions, or Secrets Manager:

1. **Self-scaling adapter (`capacity-adapter hetzner CONFIG`):** Every ten seconds it lists servers labeled
   `eignex-managed=true,eignex-deployment=ID,eignex-pool=POOL`, publishes `CapacityInventory`, fetches and verifies each
   pool's signed grant (`/capacity/grant/POOL`), renews `eignex-lease-until` labels on live servers, creates servers up
   to `desired` (capped at `maxNodes`), replaces stuck unregistered servers named in schema-2 startup retirement grants,
   and drains+deletes only Nomad-empty nodes on scale-in using the `autoscaler.token` ACL (`node { policy = "write" }`).
   When running alongside AWS/GCP pools under Nomad Autoscaler, list the Hetzner pool IDs under `externalPools` in the
   Autoscaler settings so `autoscaler.sh` leaves them to `capacity-adapter hetzner`.
2. **One-time host mTLS bootstrap:** Set `capacity.hostBootstrapSecretFile` in `coordinator.json` to the private JSON
   file holding `ca`, `certificate` and `privateKey`. On each server launch, the adapter mints a single-use, 10-minute
   bootstrap token through loopback `POST /capacity/bootstrap-tokens` and passes it in cloud-init user-data; on boot,
   `hetzner/bootstrap-hetzner.sh` exchanges that token once at `https://lab.eignex.com/worker/v1/host-bootstrap` (behind
   Caddy's existing `/worker/v1/*` proxy) and pipes the returned mTLS secret to `common/bootstrap.sh` on stdin without
   storing static private keys in cloud user-data.
3. **Baking a Hetzner snapshot:** Launch a temporary Ubuntu 24.04 VM of the target architecture (`x86_64` for `cx*`,
   `arm64` for `cax*`), run `LAB_WORKER_IMAGE=REGISTRY/WORKER@sha256:DIGEST sudo -E bash deploy/infra/hetzner/bake-hetzner.sh`,
   power off the VM, take a Hetzner snapshot, delete the builder VM, and record the numeric snapshot ID as `image`.
4. **Independent offline expiry:** Powered-off Hetzner servers still bill until deleted. Enable
   `.github/workflows/hetzner-expiry.yml` (set repository variable `HETZNER_EXPIRY_DEPLOYMENT_ID` and secret
   `HCLOUD_TOKEN`) or run `bash deploy/infra/hetzner/expire-hetzner.sh --deployment ID` /
   `eignex-lab hetzner-expire --deployment ID` from an independent scheduler every 10 minutes to delete any managed
   server whose `eignex-lease-until` label has expired or whose age exceeds 6 hours.
5. **Shared input reads & cost ranking:** Set `LAB_SHARED_INPUT_SIGNED_READS=true` on Hetzner queue targets so workers
   fetch corpus and build blobs via short-lived signed URLs from the existing regional store, and set `hourlyUsd` on
   each pool (with `market: "spot"` if you want normal cloud jobs to route to Hetzner automatically by cost).
