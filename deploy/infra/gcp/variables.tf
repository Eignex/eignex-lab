variable "project_id" { type = string }
variable "region" { type = string }
variable "scheduler_region" {
  type        = string
  default     = null
  description = "Optional Cloud Scheduler region when var.region does not host Cloud Scheduler (for example europe-west1 for europe-north1)."
}
variable "zone" { type = string }
variable "deployment_id" { type = string }
variable "pool_id" {
  type = string
  validation {
    condition     = can(regex("^[a-z][a-z0-9-]{0,47}$", var.pool_id))
    error_message = "Use a provider-neutral capacity pool identifier."
  }
}
variable "dedicated_project" {
  type = bool
  validation {
    condition     = var.dedicated_project
    error_message = "This reference adapter requires a dedicated lab project with finite Spot vCPU quotas."
  }
}
variable "image" {
  type = string
  validation {
    condition     = can(regex("^projects/[^/]+/global/images/[^/]+$", var.image))
    error_message = "Pin a baked image by name, never an image family."
  }
}
variable "machine_type" { type = string }
variable "boot_disk_type" {
  type        = string
  default     = "pd-balanced"
  description = "Boot disk type for worker instances (for example pd-balanced for N2/T2D, hyperdisk-balanced for C4A/C4)."
}
variable "boot_disk_size_gb" {
  type    = number
  default = 100
}
variable "nic_type" {
  type        = string
  default     = null
  description = "Optional GCE network interface type (for example GVNIC, required by C4A/C4/C3D/T2A machine families)."
}
variable "market" {
  type    = string
  default = "spot"
  validation {
    condition     = contains(["spot", "on-demand"], var.market)
    error_message = "Use spot or on-demand purchasing."
  }
}
variable "vcpus" { type = number }
variable "memory_mib" { type = number }
variable "bootstrap_memory_mib" {
  type        = number
  default     = null
  description = "Optional OS-visible memory baseline for bootstrap validation when a small host reserves significant kernel RAM."
}
variable "max_vcpus" { type = number }
variable "max_nodes" {
  type = number
  validation {
    condition     = var.max_nodes >= 1 && var.max_nodes <= 1000 && floor(var.max_nodes) == var.max_nodes
    error_message = "Use a finite integer node limit."
  }
}
variable "subnetwork" { type = string }
variable "network_tags" { type = list(string) }
variable "control_member" { type = string }
variable "bootstrap_secret" { type = string }
variable "signing_secret" { type = string }
variable "nomad_servers" { type = list(string) }
variable "node_class" { type = string }
variable "datacenter" {
  type    = string
  default = "lab"
}
variable "worker_image" {
  type = string
  validation {
    condition     = can(regex("^[^[:space:]]+@sha256:[0-9a-f]{64}$", var.worker_image))
    error_message = "Use the same immutable portable OCI worker from a configurable registry."
  }
}
variable "architecture" {
  type    = string
  default = "x86_64"
}
variable "minimum_features" {
  type    = list(string)
  default = ["avx2"]
}
variable "cpu_family" {
  type        = string
  default     = null
  description = "The family of the pool's declared cpu:<family> tag, such as zen2; bootstrap refuses a host whose node-capabilities.sh reports another or none. Null when the pool declares no cpu: tag."
}
variable "functions_package" {
  type        = string
  default     = null
  description = "The renewal/expiry function source ./gradlew :lab-capacity:capacityFunctions builds; by default build/capacity-functions/gcp-capacity-functions.zip of this checkout."
}
variable "manage_project_services" {
  type        = bool
  default     = true
  description = "Enable required GCP APIs inside this module; gcp-fleet disables this and enables them once for the project."
}
variable "use_shared_adapter" {
  type        = bool
  default     = false
  description = "Reuse shared_adapter_service_account instead of creating a per-pool adapter service account."
}
variable "shared_adapter_service_account" {
  type        = string
  default     = null
  description = "Fleet-level adapter service account email used when use_shared_adapter is true."
}
variable "use_shared_build" {
  type        = bool
  default     = false
  description = "Reuse shared_build_service_account instead of creating a per-pool build service account."
}
variable "shared_build_service_account" {
  type        = string
  default     = null
  description = "Fleet-level Cloud Functions build service account resource ID used when use_shared_build is true."
}
variable "use_shared_functions_storage" {
  type        = bool
  default     = false
  description = "Reuse fleet-level function source bucket, object and Artifact Registry repository instead of creating them per pool."
}
variable "shared_source_bucket" {
  type        = string
  default     = null
  description = "Fleet-level GCS bucket holding the function source archive when use_shared_functions_storage is true."
}
variable "shared_source_object" {
  type        = string
  default     = null
  description = "Fleet-level GCS object name of the function source archive when use_shared_functions_storage is true."
}
variable "shared_functions_repository" {
  type        = string
  default     = null
  description = "Fleet-level Artifact Registry repository ID for Cloud Functions images when use_shared_functions_storage is true."
}
