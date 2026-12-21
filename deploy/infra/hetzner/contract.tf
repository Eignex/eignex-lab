variable "capacity_contract" {
  type        = string
  default     = ""
  description = "Optional pool contract written by `eignex-lab capacity-export`; when set, every configured Hetzner pool must match its maxNodes, vcpus and memoryMiB."
}

locals {
  contract_by_id = var.capacity_contract == "" ? {} : {
    for pool in jsondecode(file(var.capacity_contract)).pools : pool.id => pool
  }
}

resource "terraform_data" "capacity_contract" {
  for_each = var.pools
  input    = "${var.capacity_contract}:${each.key}"
  lifecycle {
    precondition {
      condition = var.capacity_contract == "" || try(
        local.contract_by_id[each.key].maxNodes == each.value.max_nodes &&
        local.contract_by_id[each.key].vcpus == each.value.vcpus &&
        local.contract_by_id[each.key].memoryMiB == each.value.memory_mib,
        false
      )
      error_message = "Pool ${each.key} max_nodes, vcpus and memory_mib must match the capacity contract."
    }
  }
}
