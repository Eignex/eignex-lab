output "firewall_id" {
  value       = tonumber(hcloud_firewall.workers.id)
  description = "Outbound-only firewall ID to reference in adapter firewallIds."
}

output "network_id" {
  value       = var.create_network ? tonumber(hcloud_network.workers[0].id) : null
  description = "Optional private network ID when create_network = true."
}

output "pools" {
  description = "Per-pool metadata and ownership labels for capacity-adapter hetzner."
  value = {
    for id, pool in var.pools : id => {
      pool                 = id
      node_class           = pool.node_class
      deployment_id        = var.deployment_id
      ownership            = local.ownership[id]
      location             = pool.location
      server_type          = pool.server_type
      image                = pool.image
      vcpus                = pool.vcpus
      memory_mib           = pool.memory_mib
      bootstrap_memory_mib = coalesce(pool.bootstrap_memory_mib, pool.memory_mib)
      max_nodes            = pool.max_nodes
      architecture         = pool.architecture
      minimum_features     = pool.minimum_features
      cpu_family           = pool.cpu_family
      reserved_mhz         = pool.reserved_mhz
      worker_image         = pool.worker_image
      firewall_ids         = [tonumber(hcloud_firewall.workers.id)]
      network_ids          = var.create_network ? [tonumber(hcloud_network.workers[0].id)] : []
    }
  }
}

output "adapter_config_pools" {
  description = "Ready-to-paste pools array for deploy/infra/hetzner/adapter.example.json."
  value = [
    for id, pool in var.pools : {
      pool               = id
      nodeClass          = pool.node_class
      ownership          = local.ownership[id]
      location           = pool.location
      serverType         = pool.server_type
      image              = pool.image
      vcpus              = pool.vcpus
      memoryMiB          = pool.memory_mib
      bootstrapMemoryMiB = coalesce(pool.bootstrap_memory_mib, pool.memory_mib)
      maxNodes           = pool.max_nodes
      architecture       = pool.architecture
      minimumFeatures    = pool.minimum_features
      cpuFamily          = pool.cpu_family
      reservedMHz        = pool.reserved_mhz
      workerImage        = pool.worker_image
      firewallIds        = [tonumber(hcloud_firewall.workers.id)]
      networkIds         = var.create_network ? [tonumber(hcloud_network.workers[0].id)] : []
      sshKeys            = var.ssh_keys
      enableIpv4         = pool.enable_ipv4
      enableIpv6         = pool.enable_ipv6
    }
  ]
}
