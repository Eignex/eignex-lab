variable "project_id" { type = string }
variable "dedicated_project" {
  type = bool
  validation {
    condition     = var.dedicated_project
    error_message = "GCP capacity pools require a dedicated lab project with finite Spot vCPU quotas."
  }
}
variable "region" { type = string }
variable "scheduler_region" {
  type        = string
  default     = null
  description = "Optional Cloud Scheduler region when var.region does not host Cloud Scheduler (for example europe-west1 for europe-north1)."
}
variable "deployment_id" { type = string }
variable "fleet_name" {
  type        = string
  default     = "fleet"
  description = "Distinct name for fleet-level service accounts, network and function build resources."
}
variable "create_network" {
  type        = bool
  default     = true
  description = "Create a private VPC, subnet with Private Google Access, Cloud Router, Cloud NAT and egress firewall."
}
variable "subnetwork" {
  type        = string
  default     = null
  description = "Existing subnetwork self-link when create_network is false."
}
variable "subnet_cidr" {
  type    = string
  default = "10.240.0.0/20"
}
variable "network_tags" {
  type    = list(string)
  default = ["lab-nomad-private"]
}
variable "control_member" { type = string }
variable "bootstrap_secret" { type = string }
variable "signing_secret" { type = string }
variable "nomad_servers" { type = list(string) }
variable "datacenter" {
  type    = string
  default = "lab"
}
variable "functions_package" {
  type        = string
  default     = null
  description = "The renewal/expiry function source ./gradlew :lab-capacity:capacityFunctions builds; by default build/capacity-functions/gcp-capacity-functions.zip of this checkout."
}
variable "max_vcpus" {
  type    = number
  default = 128
}
variable "pools" {
  type = map(object({
    zone                 = string
    image                = string
    machine_type         = string
    boot_disk_type       = optional(string, "pd-balanced")
    boot_disk_size_gb    = optional(number, 100)
    nic_type             = optional(string)
    market               = optional(string, "spot")
    vcpus                = number
    memory_mib           = number
    bootstrap_memory_mib = optional(number)
    max_nodes            = number
    node_class           = string
    architecture         = optional(string, "x86_64")
    minimum_features     = optional(list(string), ["avx2"])
    cpu_family           = optional(string)
    worker_image         = string
  }))
}

locals {
  fleet_suffix      = substr(sha256("${var.deployment_id}/${var.fleet_name}"), 0, 12)
  fleet_prefix      = "lab-${substr(var.deployment_id, 0, 12)}-${substr(var.fleet_name, 0, 12)}-${substr(local.fleet_suffix, 0, 8)}"
  source_bucket     = "lab-${substr(var.project_id, 0, 20)}-${local.fleet_suffix}-source"
  functions_package = coalesce(var.functions_package, "${path.module}/../../../build/capacity-functions/gcp-capacity-functions.zip")
  subnetwork_link   = var.create_network ? google_compute_subnetwork.workers[0].id : var.subnetwork
}

check "subnetwork" {
  assert {
    condition     = var.create_network || (var.subnetwork != null && var.subnetwork != "")
    error_message = "Set create_network = true or provide an existing subnetwork."
  }
}

resource "google_project_service" "required" {
  for_each           = toset(["compute.googleapis.com", "iam.googleapis.com", "secretmanager.googleapis.com", "cloudfunctions.googleapis.com", "run.googleapis.com", "cloudbuild.googleapis.com", "artifactregistry.googleapis.com", "cloudscheduler.googleapis.com", "iamcredentials.googleapis.com", "storage.googleapis.com", "cloudresourcemanager.googleapis.com"])
  project            = var.project_id
  service            = each.key
  disable_on_destroy = false
}

resource "google_compute_network" "workers" {
  count                   = var.create_network ? 1 : 0
  project                 = var.project_id
  name                    = "${local.fleet_prefix}-vpc"
  auto_create_subnetworks = false
  depends_on              = [google_project_service.required]
}

resource "google_compute_subnetwork" "workers" {
  count                    = var.create_network ? 1 : 0
  project                  = var.project_id
  name                     = "${local.fleet_prefix}-private"
  region                   = var.region
  network                  = google_compute_network.workers[0].id
  ip_cidr_range            = var.subnet_cidr
  private_ip_google_access = true
}

resource "google_compute_router" "workers" {
  count   = var.create_network ? 1 : 0
  project = var.project_id
  name    = "${local.fleet_prefix}-router"
  region  = var.region
  network = google_compute_network.workers[0].id
}

resource "google_compute_router_nat" "workers" {
  count                              = var.create_network ? 1 : 0
  project                            = var.project_id
  name                               = "${local.fleet_prefix}-nat"
  router                             = google_compute_router.workers[0].name
  region                             = var.region
  nat_ip_allocate_option             = "AUTO_ONLY"
  source_subnetwork_ip_ranges_to_nat = "LIST_OF_SUBNETWORKS"
  subnetwork {
    name                    = google_compute_subnetwork.workers[0].id
    source_ip_ranges_to_nat = ["ALL_IP_RANGES"]
  }
}

resource "google_compute_firewall" "egress" {
  count              = var.create_network ? 1 : 0
  project            = var.project_id
  name               = "${local.fleet_prefix}-egress"
  network            = google_compute_network.workers[0].id
  direction          = "EGRESS"
  target_tags        = var.network_tags
  destination_ranges = ["0.0.0.0/0"]
  allow {
    protocol = "tcp"
    ports    = ["443", "4647"]
  }
  allow {
    protocol = "udp"
    ports    = ["53", "123"]
  }
  allow {
    protocol = "tcp"
    ports    = ["53"]
  }
}

# Only the read-only adapter and Cloud Functions build identities are shared across pools.
# Each pool keeps its own scaler service account so an active pool's lease never authorizes resizing an expired pool.
resource "google_service_account" "shared" {
  for_each   = toset(["adapter", "build"])
  project    = var.project_id
  account_id = "lab-${local.fleet_suffix}-${each.key}"
  depends_on = [google_project_service.required]
}

resource "google_service_account_iam_member" "control" {
  service_account_id = google_service_account.shared["adapter"].name
  role               = "roles/iam.serviceAccountTokenCreator"
  member             = var.control_member
}

resource "google_project_iam_custom_role" "read" {
  project     = var.project_id
  role_id     = "labCapacityRead${local.fleet_suffix}"
  title       = "Lab capacity fleet inventory"
  permissions = ["compute.instanceGroupManagers.get", "compute.instanceGroupManagers.list", "compute.instances.get", "compute.instances.list", "compute.zones.get", "compute.zoneOperations.get"]
  depends_on  = [google_project_service.required]
}

resource "google_project_iam_member" "read" {
  project = var.project_id
  role    = google_project_iam_custom_role.read.name
  member  = "serviceAccount:${google_service_account.shared["adapter"].email}"
}

resource "google_storage_bucket" "source" {
  project                     = var.project_id
  name                        = local.source_bucket
  location                    = var.region
  uniform_bucket_level_access = true
  public_access_prevention    = "enforced"
  depends_on                  = [google_project_service.required]
}

resource "google_storage_bucket_object" "source" {
  name   = "functions-${filesha256(local.functions_package)}.zip"
  bucket = google_storage_bucket.source.name
  source = local.functions_package
}

resource "google_storage_bucket_iam_member" "build_read" {
  bucket = google_storage_bucket.source.name
  role   = "roles/storage.objectViewer"
  member = "serviceAccount:${google_service_account.shared["build"].email}"
}

resource "google_artifact_registry_repository" "functions" {
  project       = var.project_id
  location      = var.region
  repository_id = "${local.fleet_prefix}-functions"
  format        = "DOCKER"
  depends_on    = [google_project_service.required]
}

resource "google_artifact_registry_repository_iam_member" "build_write" {
  project    = var.project_id
  location   = var.region
  repository = google_artifact_registry_repository.functions.name
  role       = "roles/artifactregistry.writer"
  member     = "serviceAccount:${google_service_account.shared["build"].email}"
}

resource "google_project_iam_member" "build_logs" {
  project = var.project_id
  role    = "roles/logging.logWriter"
  member  = "serviceAccount:${google_service_account.shared["build"].email}"
}

resource "google_project_iam_member" "build_source_read" {
  project = var.project_id
  role    = "roles/storage.objectViewer"
  member  = "serviceAccount:${google_service_account.shared["build"].email}"
}

module "pool" {
  source                         = "../gcp"
  for_each                       = var.pools
  project_id                     = var.project_id
  dedicated_project              = var.dedicated_project
  region                         = var.region
  scheduler_region               = var.scheduler_region
  zone                           = each.value.zone
  deployment_id                  = var.deployment_id
  pool_id                        = each.key
  image                          = each.value.image
  machine_type                   = each.value.machine_type
  boot_disk_type                 = each.value.boot_disk_type
  boot_disk_size_gb              = each.value.boot_disk_size_gb
  nic_type                       = each.value.nic_type
  market                         = each.value.market
  vcpus                          = each.value.vcpus
  memory_mib                     = each.value.memory_mib
  bootstrap_memory_mib           = each.value.bootstrap_memory_mib
  max_nodes                      = each.value.max_nodes
  max_vcpus                      = var.max_vcpus
  subnetwork                     = local.subnetwork_link
  network_tags                   = var.network_tags
  control_member                 = var.control_member
  bootstrap_secret               = var.bootstrap_secret
  signing_secret                 = var.signing_secret
  nomad_servers                  = var.nomad_servers
  node_class                     = each.value.node_class
  datacenter                     = var.datacenter
  architecture                   = each.value.architecture
  minimum_features               = each.value.minimum_features
  cpu_family                     = each.value.cpu_family
  worker_image                   = each.value.worker_image
  functions_package              = var.functions_package
  manage_project_services        = false
  use_shared_adapter             = true
  shared_adapter_service_account = google_service_account.shared["adapter"].email
  use_shared_build               = true
  shared_build_service_account   = google_service_account.shared["build"].id
  use_shared_functions_storage   = true
  shared_source_bucket           = google_storage_bucket.source.name
  shared_source_object           = google_storage_bucket_object.source.name
  shared_functions_repository    = google_artifact_registry_repository.functions.id
  depends_on                     = [google_project_service.required, google_storage_bucket_iam_member.build_read, google_artifact_registry_repository_iam_member.build_write, google_project_iam_member.build_logs, google_project_iam_member.build_source_read]
}

output "adapter_service_account" { value = google_service_account.shared["adapter"].email }
output "subnetwork" { value = local.subnetwork_link }
output "pools" {
  value = { for id, pool in module.pool : id => {
    project                = var.project_id
    zone                   = pool.zone
    group_name             = pool.group_name
    ownership              = pool.ownership
    lease_bucket           = pool.lease_bucket
    renew_url              = pool.renew_url
    expiry_url             = pool.expiry_url
    scaler_service_account = pool.scaler_service_account
    max_nodes              = var.pools[id].max_nodes
  } }
}
output "adapter_config_pools" {
  value = [for id, pool in module.pool : {
    POOL      = id
    ZONE      = pool.zone
    GROUP     = pool.group_name
    OWNERSHIP = pool.ownership
    BUCKET    = pool.lease_bucket
    MAX_NODES = var.pools[id].max_nodes
    renewUrl  = pool.renew_url
  }]
}
