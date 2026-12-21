variable "deployment_id" {
  type        = string
  description = "Distinct deployment label value (1..63 chars, alphanumeric ends) stamped on all managed Hetzner resources."
  validation {
    condition     = can(regex("^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$", var.deployment_id))
    error_message = "deployment_id must be a valid Hetzner label value."
  }
}

variable "worker_endpoint" {
  type        = string
  description = "Coordinator worker API base URL reachable from Hetzner workers (for example https://lab.eignex.com/worker/v1)."
  validation {
    condition     = startswith(var.worker_endpoint, "https://")
    error_message = "worker_endpoint must use https://."
  }
}

variable "nomad_servers" {
  type        = list(string)
  description = "Nomad server RPC endpoints reachable from Hetzner workers (for example [\"lab.eignex.com:4647\"])."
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
  default     = 128
  description = "Overall vCPU ceiling checked against each pool's max_nodes * vcpus."
}

variable "create_network" {
  type        = bool
  default     = false
  description = "Create a private Hetzner Cloud network and subnet for worker-to-worker private networking."
}

variable "network_zone" {
  type    = string
  default = "eu-central"
}

variable "network_cidr" {
  type    = string
  default = "10.242.0.0/16"
}

variable "subnet_cidr" {
  type    = string
  default = "10.242.0.0/20"
}

variable "ssh_keys" {
  type        = list(string)
  default     = []
  description = "Optional Hetzner SSH key names attached to workers for break-glass access (inbound SSH stays blocked by the firewall)."
}

variable "pools" {
  type = map(object({
    location             = string
    server_type          = string
    image                = string
    vcpus                = number
    memory_mib           = number
    bootstrap_memory_mib = optional(number)
    max_nodes            = number
    node_class           = string
    architecture         = optional(string, "x86_64")
    minimum_features     = optional(list(string), ["avx2"])
    cpu_family           = optional(string)
    reserved_mhz         = optional(number, 2000)
    worker_image         = string
    enable_ipv4          = optional(bool, true)
    enable_ipv6          = optional(bool, true)
  }))
  validation {
    condition     = length(var.pools) > 0
    error_message = "Define at least one Hetzner worker pool."
  }
  validation {
    condition = alltrue([
      for id, pool in var.pools :
      can(regex("^[a-zA-Z0-9]([a-zA-Z0-9._-]{0,61}[a-zA-Z0-9])?$", id)) &&
      pool.max_nodes >= 1 && pool.max_nodes <= 1000 &&
      pool.vcpus >= 1 && pool.memory_mib >= 1024 &&
      can(regex("^[^\\s]+@sha256:[0-9a-f]{64}$", pool.worker_image))
    ])
    error_message = "Each pool needs a valid label id, positive max_nodes/vcpus/memory_mib and an immutable @sha256 worker_image digest."
  }
}
