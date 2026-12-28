variable "region" {
  type        = string
  description = "OCI region identifier (for example eu-frankfurt-1, eu-stockholm-1, us-ashburn-1)."
  validation {
    condition     = can(regex("^[a-z0-9-]+$", var.region))
    error_message = "region must be a valid OCI region identifier."
  }
}

variable "compartment_id" {
  type        = string
  description = "Dedicated OCI compartment OCID for disposable lab workers."
  validation {
    condition     = can(regex("^ocid1\\.[a-z0-9]+\\.[a-z0-9]+\\.[a-z0-9-]*\\.[a-zA-Z0-9._-]+$", var.compartment_id))
    error_message = "compartment_id must be a valid OCI OCID."
  }
}

variable "tenancy_ocid" {
  type        = string
  default     = ""
  description = "Root tenancy OCID; required only when create_iam_policy is true or quota_statements is non-empty."
  validation {
    condition     = var.tenancy_ocid == "" || can(regex("^ocid1\\.tenancy\\.[a-z0-9]+\\.[a-z0-9-]*\\.[a-zA-Z0-9._-]+$", var.tenancy_ocid))
    error_message = "tenancy_ocid must be empty or a valid OCI tenancy OCID."
  }
}

variable "deployment_id" {
  type        = string
  description = "Distinct deployment tag value (1..63 chars, alphanumeric ends) stamped on all managed OCI resources."
  validation {
    condition     = can(regex("^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$", var.deployment_id))
    error_message = "deployment_id must be a valid tag value."
  }
}

variable "worker_endpoint" {
  type        = string
  description = "Coordinator worker API base URL reachable from OCI workers (for example https://lab.eignex.com/worker/v1)."
  validation {
    condition     = startswith(var.worker_endpoint, "https://")
    error_message = "worker_endpoint must use https://."
  }
}

variable "nomad_servers" {
  type        = list(string)
  description = "Nomad server RPC endpoints reachable from OCI workers (for example [\"lab.eignex.com:4647\"])."
  validation {
    condition     = length(var.nomad_servers) > 0
    error_message = "Specify at least one Nomad server RPC address."
  }
}

variable "datacenter" {
  type    = string
  default = "lab"
}

variable "max_vcpus" {
  type        = number
  default     = 64
  description = "Overall vCPU ceiling checked against each pool's max_nodes * vcpus."
}

variable "vcn_cidr" {
  type    = string
  default = "10.244.0.0/16"
}

variable "subnet_cidr" {
  type    = string
  default = "10.244.0.0/20"
}

variable "vcn_dns_label" {
  type    = string
  default = "labworkers"
}

variable "subnet_dns_label" {
  type    = string
  default = "workers"
}

variable "create_iam_policy" {
  type        = bool
  default     = false
  description = "Create a least-privilege IAM group and compartment-scoped policy for the capacity adapter (requires tenancy_ocid and tenancy IAM admin rights)."
}

variable "quota_statements" {
  type        = list(string)
  default     = []
  description = "Optional OCI compartment quota statements (for example [\"set compute-core quota standard-e4-core-count to 16 in compartment lab-workers\"]). Requires tenancy_ocid."
}

variable "ssh_authorized_keys" {
  type        = string
  default     = null
  description = "Optional SSH public key string attached to workers (inbound SSH remains blocked by the security list)."
}

variable "pools" {
  type = map(object({
    availability_domains = list(string)
    shape                = string
    ocpus                = optional(number)
    memory_in_gbs        = optional(number)
    image_id             = string
    boot_volume_size_gb  = optional(number, 100)
    preemptible          = optional(bool, true)
    vcpus                = number
    memory_mib           = number
    bootstrap_memory_mib = optional(number)
    max_nodes            = number
    node_class           = string
    architecture         = optional(string, "x86_64")
    minimum_features     = optional(list(string))
    cpu_family           = optional(string)
    reserved_mhz         = optional(number, 2000)
    worker_image         = string
    assign_public_ip     = optional(bool, true)
  }))
  validation {
    condition     = length(var.pools) > 0
    error_message = "Define at least one OCI worker pool."
  }
  validation {
    condition = alltrue([
      for id, pool in var.pools :
      can(regex("^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$", id)) &&
      length(pool.availability_domains) > 0 &&
      can(regex("^ocid1\\.[a-z0-9]+\\.[a-z0-9]+\\.[a-z0-9-]*\\.[a-zA-Z0-9._-]+$", pool.image_id)) &&
      pool.max_nodes >= 1 && pool.max_nodes <= 1000 &&
      pool.vcpus >= 1 && pool.memory_mib >= 1024 &&
      pool.boot_volume_size_gb >= 50 &&
      (!endswith(pool.shape, ".Flex") || (pool.ocpus != null && pool.ocpus > 0 && pool.memory_in_gbs != null && pool.memory_in_gbs > 0)) &&
      can(regex("^[^\\s]+@sha256:[0-9a-f]{64}$", pool.worker_image))
    ])
    error_message = "Each pool needs a valid tag id, availability_domains, image_id OCID, positive limits (plus ocpus/memory_in_gbs for Flex shapes), boot_volume_size_gb >= 50, and an immutable @sha256 worker_image digest."
  }
}
