# Cloud capacity modules

OpenTofu modules and host scripts for disposable Linux cloud workers (GCP Spot, Hetzner Cloud and Oracle Cloud Infrastructure) that join the Mac's Nomad server:
`gcp/` (one GCP pool), `gcp-fleet/` (multi-pool GCP fleet with shared read-only adapter/build identities,
independent per-pool scaler identities, and optional VPC/Cloud NAT), `hetzner/` (Hetzner Cloud outbound-only firewall,
optional private network, host bootstrap/bake scripts and independent expiry watchdog for self-scaling EU shared pools),
`oci/` (Oracle Cloud Infrastructure outbound-only VCN/subnet/security list, optional least-privilege IAM policy and
compartment quotas, host bootstrap/bake scripts and independent expiry watchdog for self-scaling preemptible or on-demand pools),
`common/` (image bake, bootstrap and interruption scripts), `tests/` (bash tests against stubs) and `validate.sh`
(offline format/schema check). The renewal and expiry functions they deploy are built from the `lab-capacity` module.

## Regional input cache

`eignex-lab input-signer --config FILE` is an optional loopback-only native signing service. Its JSON configuration
accepts optional `provider` (`gcs`, default), `bucket`, optional `port` (8093), and `serviceAccount`, and signs
GCS V4 XML API URLs (`GOOG4-RSA-SHA256`) through IAM Credentials `signBlob` using Application Default Credentials
with no private key file. The signer returns five-minute URLs, never corpus bytes, and only signs input reads or
conditional writes under a SHA-256 content key or a corpus-pack key. It never distributes provider credentials.
Configure native workers/coordinator with `LAB_SHARED_INPUT_SIGNER=http://127.0.0.1:8093/`.
`nomad/native-services.sh` accepts an optional `inputSigner` containing an absolute `config` path and runs the
signer from `labLauncher`, independent of Nomad and lab restarts: an update leaves it on the release it started on,
and `--install` restarts it only when its plist changed.

Cloud preparations obtain upload URLs through their authenticated, leased worker API session. An attempt-scoped
loopback relay lets consumer cache publishers request the same capabilities without receiving the worker token.
The coordinator signs metadata only; native and cloud uploads send bytes directly to the regional store.

Cloud preparations keep their build archives there too, under `build-blobs/<sha256>`, and cloud solves read them
from the regional bucket, so a build never crosses the Mac. The coordinator checks such an archive by its content
hash and fetches it only when it reads one itself; source checks stage their files from its own source archive of
the same commit. Native preparations keep uploading to the coordinator. Configure a bucket lifecycle rule expiring
`build-blobs/` after one day: a job from earlier days cannot be replayed from its stored build, and build reuse
rebuilds instead.

Cloud solves may keep large outputs there as well, under `result-blobs/<sha256>` (see `deploy/nomad/README.md`).
The coordinator signs the conditional PUT, HEAD and GET of that prefix through the loopback signer; cloud workers
never read it. Expire `result-blobs/` after 30 days in bucket lifecycle settings; expired outputs stay listed and
read as unavailable. A signer older than the prefix refuses the key, and workers then keep sending those outputs to
the coordinator.

Portable workers use an HTTPS store and paths/checksums; cloud workers set `LAB_SHARED_INPUT_SIGNED_READS=true` in
their queue target environment so `HEAD`/`GET` reads of `corpus/`, `corpus-packs/`, `input-blobs/` and
`build-blobs/` request short-lived signed URLs through their leased worker session (`result-blobs/` remains
coordinator-only).

Apply a module only after reviewing a real plan with the intended project, private routing, instance quota, images
and secrets. There are no provider credentials in an experiment, portable worker, manifest, or shared Kotlin
execution code. Provider APIs are called only by the Mac inventory adapter and the independent cloud functions,
both from the `lab-capacity` module over JDK HTTP (OAuth on GCP), with no provider SDK; the host bootstrap and
interruption scripts call GCP's metadata and Secret Manager APIs with curl.

## Capacity functions

The renewal and expiry functions are Kotlin (`lab-capacity`, `com.eignex.lab.cloud`) on the Cloud Functions
`java21` runtime, and verify grants with the same `CapacityGrants` code the coordinator signs them with.
`./gradlew :lab-capacity:capacityFunctions` packages `gcp-capacity-functions.zip` (one self-contained jar for the
Cloud Functions Java buildpack) reproducibly into `build/capacity-functions/`. Build it from the commit being
applied before `tofu plan`; the modules read it from this checkout's `build/capacity-functions/`, or from the path
in their `functions_package` variable, and change the functions only when the package's hash changes. Each function
has 512 MB and the client compiler alone (`JAVA_TOOL_OPTIONS`). A cold JVM loads the code and makes its first TLS
request in 0.7 seconds on a desktop; expect a few seconds on a 512 MB function, well inside the 60-second timeout.
The Mac adapter allows a renewal invocation 30 seconds, and its ten-second renewals keep the renewal functions warm.

## GCP Spot and fleets

`gcp/` implements inventory, fresh signed grants, 30-minute renewable leases, five-minute cloud expiry, private host
bootstrap and preemption draining using a zonal managed instance group (`market` defaults to `spot`; `on-demand` is
also supported for Spot fallback pools). `gcp-fleet/` manages several GCP pools together with one shared read-only
adapter service account, independent per-pool scaler service accounts (so an active pool's lease never authorizes
resizing an expired pool), one shared function build bucket/repository, and an optional private VPC with Private
Google Access and Cloud NAT (`create_network = true`). Keep each size in its own node class and managed instance
group: mixing sizes inside a homogeneous pool would invalidate bootstrap validation, CPU quota conversion and
global vCPU accounting.

Spot groups start at zero with opportunistic updates and no surge, delete preempted VMs and their boot disks, and
report `ZONE_RESOURCE_POOL_EXHAUSTED*` failures as `UnfulfillableCapacity` so `SpotFallback` shifts work to other
GCP zones or a configured on-demand fallback. Private VMs have no external address: either let `gcp-fleet/` create
the VPC and Cloud NAT or supply an existing private subnetwork with outbound routing to `lab.eignex.com:4647`,
`https://lab.eignex.com/worker/v1`, the worker registry and Secret Manager.

1. Bake a Linux image with Docker, iptables, curl 8 or newer, jq and any private network client; the host scripts
   need no Python or cloud SDK. From this checkout, run
   `LAB_WORKER_IMAGE=REGISTRY/WORKER@sha256:DIGEST sudo -E bash deploy/infra/common/bake.sh` on the builder, which
   also needs unzip. Build the portable worker with `deploy/nomad/worker.Dockerfile` first. Record the base image
   ID, package lock, OCI digest, architecture, Nomad version and toolchain, then publish a named immutable GCE
   image. Do not bake credentials or running lab state into it. This recipe installs checksum-pinned Nomad and
   pre-pulls the immutable OCI image.
2. Put host-only client identity in an existing Secret Manager secret: JSON keys `ca`, `certificate`, `privateKey`,
   optional `bindAddress`, and optional `networkCommand` (an absolute executable argv for private network join).
   The client cert must belong to the same Nomad CA. The worker service account receives access only to this
   secret. No server CA signing key, management ACL, provider control key or capacity signing key belongs here.
3. Put the exact trimmed contents of the coordinator's private capacity token file into a **different** existing
   secret, accessible only to the cloud renewal function. The module references secret IDs and never reads their
   values into Terraform state or startup scripts.
4. Copy `gcp/terraform.tfvars.example` (one pool) or `gcp-fleet/terraform.tfvars.example` (fleet) outside version
   control; supply pinned IDs and a private subnetwork (or `create_network = true` in `gcp-fleet/`). Workers need
   only outbound access: the Mac's Nomad RPC at `lab.eignex.com:4647` (the home router forwards it; mutual TLS and
   ACLs guard it, and the server advertises the home address), the worker API at `https://lab.eignex.com/worker/v1`,
   artifact/registry access, DNS, Secret Manager and time synchronization. Run `tofu init`, `tofu plan`, review,
   then `tofu apply`.
5. Use ADC and service-account impersonation for Mac control: copy `gcp/adapter.example.json` or
   `gcp-fleet/adapter-fleet.example.json` into private configuration and run `eignex-lab capacity-adapter gcp
   CONFIG` as a supervised independent Mac service via `nomad/native-services.sh` (`capacityAdapter` or
   `capacityAdapters`, with `"provider": "gcp"`). It runs from an immutable release with a small JVM and no lab
   configuration, and `--install` restarts it only when its launcher or configuration path changes.
   `capacity-adapter gcp CONFIG --once` publishes and renews once and exits 1 on failure. Idle zero-sized pools
   with verified zero-demand grants skip renewal invocations. The adapter reads gcloud's Application Default
   Credentials (an `authorized_user`, or an `impersonated_service_account` over one; federated `external_account`
   files are not supported) and impersonates the adapter's `serviceAccount` for access and invoker identity tokens.
   With a `contract`, also set each pool's `MAX_NODES`. Point the coordinator capacity settings at the resulting
   inventory file.
6. Use `bash deploy/nomad/autoscaler.sh SETTINGS CAPACITY_SETTINGS PRIVATE_OUTPUT --install-runtime` to render
   private policies and install checksum-pinned Autoscaler 0.6.0. Generate an impersonated ADC configuration for
   each pool's scaler service account (from `pools[ID].scaler_service_account`, for example
   `gcloud auth application-default login --impersonate-service-account=SCALER_EMAIL`) and reference that trusted
   private credential configuration in that `gce-mig` pool target's `credentials` option; do not download a
   service-account key. Run the Autoscaler as a supervised Mac service via `nomad/native-services.sh` (`autoscaler`,
   including `compute.googleapis.com` in `awaitHosts` and setting `restartFile` to match `capacity.scalerRestartFile`).
   Give it a dedicated ACL using `deploy/nomad/autoscaler-policy.hcl`, mTLS, and the private collector endpoint.
   Policies use fresh instantaneous demand, fail on query errors, grow from zero, and select only empty nodes for
   voluntary removal.
7. Cloud job templates must use `statusHostVolume: "lab-status"`. This mounts only the read-only interruption
   marker directory and sets `LAB_WORKER_DRAIN_FILE`. The host adapter detects preemption, writes the marker, then
   stops its Nomad client with a 60-second drain deadline. Abrupt disappearance still uses durable fencing and
   whole-iteration replacement. Workloads cannot access host cloud credentials, the Docker socket or host TLS; host
   `DOCKER-USER` rules block container metadata HTTP access. Keep host networking off.

Use a **dedicated GCP project**, with finite Spot/preemptible CPU and regional machine-family quotas matching the
intended provider `quotaGroups` vCPU ceiling. The module validates each pool's `maxNodes * vcpus` against its budget; MIG itself
has no hard maximum. Verify the actual project quotas and denial of an oversized resize before rollout. A dedicated
project also bounds the project-level Compute/IAM permissions needed by this adapter.

The adapter publishes inventory before requesting a signed grant from `/capacity/grant/POOL`. The coordinator
requires healthy volumes and provider/Nomad observations no older than 30 seconds. The scaler's custom resize role
is conditional on `request.time`. It starts with no resize binding, and only the cloud renewal function creates and
advances its dedicated conditional binding to cloud time plus 30 minutes after verifying a fresh signed coordinator
grant. The function reads IAM policy version 3, validates the binding before extending the GCS lease, changes only
the exact dedicated scaler binding, and preserves its etag and all unrelated bindings. The Mac adapter can invoke
the function and read inventory; it cannot edit IAM, read the signing key, or renew a lease directly. The scaler
cannot alter its own binding. The independent expiry function resizes the managed group to zero after the lease
expires; natural IAM deadline expiry also prevents a stale scaler reopening it. Detection is within 35 minutes plus
IAM propagation, scheduler and termination latency. A six-hour host watchdog is a secondary bound; it does not
replace expiry because a MIG replaces independently stopped hosts.

The cloud renewal identity necessarily has project `getIamPolicy`/`setIamPolicy`: this is administrative code in
the dedicated lab project. Review it and restrict deployment access. Never give that role to the Mac, worker or
scaler. Do not grant these service accounts additional inherited resize permissions that bypass the lease. The
module creates separate worker, adapter, scaler, renewal, expiry, scheduler and build service accounts and creates
no private service-account keys. Only host bootstrap reads the bootstrap secret; only renewal reads the separate
capacity signing secret. Cloud Run functions require dedicated authenticated invokers, with no `allUsers` grant.
Function image builds use a separate build account/repository, unrelated to the experiment worker registry. Enable
Cloud Monitoring alerting for function/scheduler failures and verify its notification route before production use.

Ordinary grants are schema 1; action grants (startup replacement) are schema 2, and GCP renewal rejects startup
actions. Host images arm the six-hour lifetime timer before secret retrieval or bootstrap prechecks. The GCP
startup script calls `/opt/eignex-lab/bootstrap-gcp.sh`; bake the image and apply the template from the same
checkout.

The image bootstrap checks the actual vCPU count, available memory, architecture and common SIMD flags before
enabling the client. It publishes the CPU family `node-capabilities.sh` derives (the `cpu:<family>` tag in
[usage](../../docs/runs.md#optional-controls)) as node meta `lab_cpu_family`, empty for a CPU it does not know. A
pool whose capacity and queue settings declare a `cpu:` tag sets its module's `cpu_family` to the same family, and
bootstrap then refuses a host that reports another or none. Templates provide an initial `attr.cpu.usablecompute`
calibration. The coordinator reads ready, eligible clients and recalibrates the Nomad CPU request and exact
frequency constraint together for each compatible shape. Architecture, vCPU count and memory remain pool
requirements; GHz can vary among shapes. Blocked, unallocated sessions can be replaced with another shape's
calibration without changing frozen inputs, worker releases or vCPU budgets. Bound allocations remain untouched.
Conversion preserves Docker's actual hard vCPU ceiling. The default host CPU reserve is 2000 MHz and memory
reserve is 1024 MiB; keep the policy's additional resource reserve consistent. Changing image, instance type,
reserve, architecture or toolchain creates a new pool calibration and execution provenance.

Small-node bootstrap checks use a separate OS-visible memory baseline (`bootstrap_memory_mib`), because baked
kernels can reserve a significant fixed amount of an 8-GiB machine's RAM. Nominal `memory_mib` still describes the
homogeneous cloud shape. Never assume that all of it is schedulable: measure Nomad's node memory minus its host
reserve and set the capacity pool reserve and queue memory ceiling to fit that measured value.

Generated autoscaler files contain private ACL/capacity credentials (directory 0700, files 0600). Keep them outside
Git and exported artifacts. Normal lab updates must not restart Nomad agents or active worker allocations. A
control host restart should independently restart the inventory adapter, collector and autoscaler. Expiry requires
none of them.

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
   When running alongside GCP pools under Nomad Autoscaler, list the Hetzner pool IDs under `externalPools` in the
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
5. **Shared input reads, cost ranking & hourly billing:** Set `LAB_SHARED_INPUT_SIGNED_READS=true` on Hetzner queue
   targets so workers fetch corpus and build blobs via short-lived signed URLs from the existing regional store, and
   set `hourlyUsd` on each pool (with `market: "spot"` if you want normal cloud jobs to route to Hetzner automatically
   by cost). Because Hetzner Cloud bills servers in full started 1-hour increments, set `"billingIncrementMs": 3600000`,
   `"billingRolloverBufferMs": 300000`, and a short `"idleMs": 60000` on Hetzner pools in `capacity.json` so idle nodes
   stay warm for reuse until the last five minutes of their paid hour, and pass a registered key in `"sshKeys"` in the
   Hetzner adapter config to suppress per-server root-password emails.

## Oracle Cloud Infrastructure (OCI)

`oci/` provisions a dedicated worker VCN, Internet Gateway, route table, outbound-only `oci_core_security_list`
(TCP 443, TCP 4647, DNS 53, NTP 123; zero ingress rules), regional subnet, optional least-privilege IAM group/policy
scoped strictly to the worker compartment (`create_iam_policy = true`), and optional hard compartment OCPU quotas
(`quota_statements`).

> **Bill safety on OCI Free Trial (\$300 / 30 days):** Oracle does not automatically charge your card when the 30-day
> trial or \$300 credit expires. Leave the account on Free Trial (do **not** click "Upgrade to Pay-As-You-Go") for a
> hard \$0 ceiling — Oracle stops and reclaims paid trial instances automatically. Preemptible Flex shapes
> (`preemptible = true`, 50% discount) work during the Free Trial, and 10 TB/month of outbound transfer is free.
> If you later upgrade to PAYG, set `quota_statements` in `oci/` to enforce a cloud-side OCPU ceiling alongside the
> lab's `maxNodes`, `quotaGroups`, signed leases, and independent expiry watchdog.

1. **Self-scaling adapter (`capacity-adapter oci CONFIG`):** Every ten seconds it lists OCI Compute instances in the
   configured compartment (using pure-JDK RSA-SHA256 HTTP Signature v1 — no OCI SDK; both PKCS#8 and OCI Console
   PKCS#1 PEM private keys are supported), filters to non-`TERMINATED` instances tagged
   `eignex-managed=true,eignex-deployment=ID,eignex-pool=POOL,eignex-ownership=OWN`, publishes `CapacityInventory`,
   verifies each pool's signed coordinator grant (`/capacity/grant/POOL`), renews `eignex-lease-until` freeform tags,
   launches instances up to `desired` (capped at `maxNodes`) while failing over across configured `availabilityDomains`
   on `Out of host capacity`, reaps `STOPPED` instances, retires stuck unregistered instances named in schema-2 startup
   retirement grants, and drains+terminates only Nomad-empty nodes on scale-in. Every termination passes
   `preserveBootVolume=false` (and `preemptibleInstanceConfig` sets `preserveBootVolume=false`), so orphaned boot
   volumes never linger or bill. List OCI pool IDs under `externalPools` in Autoscaler settings when running alongside
   GCP pools.
2. **OCPU vs. vCPU mapping on Flex shapes:** OCI bills x86_64 Flex shapes (`VM.Standard.E4.Flex`, `VM.Standard.E5.Flex`)
   at **1 OCPU = 2 vCPUs** (`ocpus = 4` for `vcpus = 8`), and ARM64 Ampere Flex shapes (`VM.Standard.A1.Flex`) at
   **1 OCPU = 1 vCPU** (`ocpus = 8` for `vcpus = 8`). `OciCapacityAdapter` validates `ocpus` and `memoryInGBs` on Flex
   shapes and `bootVolumeSizeInGBs >= 50`.
3. **One-time host mTLS bootstrap and IMDSv2 preemption draining:** Launched instances disable legacy IMDSv1
   (`areLegacyImdsEndpointsDisabled = true`). On boot, `oci/bootstrap-oci.sh` reads the instance OCID from IMDSv2
   (`http://169.254.169.254/opc/v2/instance/id` with `Authorization: Bearer Oracle`), exchanges its single-use
   coordinator bootstrap token at `https://lab.eignex.com/worker/v1/host-bootstrap`, and pipes the mTLS secret to
   `common/bootstrap.sh` on stdin (`oci/<instance-ocid>`). `common/interruption.sh` polls IMDSv2
   `/opc/v2/instance/` every five seconds and drains Nomad cleanly when `instancePreemptionAction` appears (~2 minutes
   before preemption).
4. **Baking an OCI Custom Image:** Launch a temporary Ubuntu 24.04 VM of the target architecture (`x86_64` for
   `VM.Standard.E4/E5.Flex`, `arm64` for `VM.Standard.A1.Flex`), run
   `LAB_WORKER_IMAGE=REGISTRY/WORKER@sha256:DIGEST sudo -E bash deploy/infra/oci/bake-oci.sh`, create a Custom Image
   in OCI Console (or via `oci compute image create`), terminate the builder VM with `preserveBootVolume=false`, and
   record the Custom Image OCID as `image_id` / `imageId`.
5. **Independent offline expiry:** Enable `.github/workflows/oci-expiry.yml` (set repository variables
   `OCI_EXPIRY_DEPLOYMENT_ID`, `OCI_COMPARTMENT_ID`, `OCI_REGION` and secrets `OCI_TENANCY_OCID`, `OCI_USER_OCID`,
   `OCI_FINGERPRINT`, `OCI_PRIVATE_KEY_PEM`) or run `bash deploy/infra/oci/expire-oci.sh` /
   `eignex-lab oci-expire` from an independent scheduler every 10 minutes to terminate (with
   `preserveBootVolume=false`) any managed instance whose `eignex-lease-until` tag has expired or whose age exceeds
   6 hours.
6. **Shared input reads, cost ranking & per-second billing:** Set `LAB_SHARED_INPUT_SIGNED_READS=true` on OCI queue
   targets and set `hourlyUsd` on each pool in `capacity.json` (with `quotaGroups` if running alongside GCP/Hetzner).
   OCI bills compute per second (60-second minimum), so no hourly `billingIncrementMs` wait is needed and idle nodes
   retire promptly after `idleMs` / `idleUnqueuedMs`.

## Validation and live gates

`./gradlew :lab-capacity:check` tests grant freshness, ownership, IAM lease renewal and expiry ordering and checks
the function package holds its Java 21 handlers. `CapacityAdapterTest`, `GcpCapacityAdapterTest`,
`HetznerCapacityAdapterTest` and `OciCapacityAdapterTest` test the inventory adapters' boot accounting, publication,
independent renewals and self-scaling reconciliation.
`bash deploy/infra/tests/test_host_scripts.sh` tests host bootstrap rejection, the rendered Nomad client, secret
handling and preemption draining against stubs. `bash deploy/infra/validate.sh` installs a checksum-pinned OpenTofu
on Linux amd64 and checks formatting/schema without account credentials or applying changes. Provider schemas and
lock files are pinned. These checks cannot establish actual IAM authorization, Spot availability or time-to-delete.

Before rolling out a new project or pool shape, run a real cloud-only canary from zero, record CPU/memory
enforcement, co-locate multiple fitting experiments, revoke a worker after the first arm, and verify all unfinished
arms rerun together. Observe no-capacity and quota failures in the collector report. Let an empty worker retire
without affecting busy neighbors. Finally stop the Mac and autoscaler for longer than the lease: verify target
size reaches zero, all workers and auto-delete disks disappear, and **no replacement appears**. Attempt a resize
with the stale scaler identity after its IAM deadline and verify denial, even with an otherwise valid OAuth token,
and verify renewal with an old grant fails. Restart control services and verify only fresh reconciliation reopens
capacity. Retain project/pool IDs, timestamps, grants with signatures redacted, cloud audit events and allocation
provenance as gate evidence.
