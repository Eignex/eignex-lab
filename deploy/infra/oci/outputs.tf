output "vcn_id" {
  value       = oci_core_vcn.workers.id
  description = "Dedicated worker VCN OCID."
}

output "subnet_id" {
  value       = oci_core_subnet.workers.id
  description = "Outbound-only regional worker subnet OCID to reference in adapter subnetId."
}

output "security_list_id" {
  value       = oci_core_security_list.workers.id
  description = "Outbound-only security list OCID attached to the worker subnet."
}

output "capacity_adapter_group_id" {
  value       = var.create_iam_policy ? oci_identity_group.capacity_adapter[0].id : null
  description = "Optional least-privilege IAM group OCID when create_iam_policy = true."
}

output "pools" {
  description = "Per-pool metadata and ownership tags for capacity-adapter oci."
  value = {
    for id, pool in var.pools : id => {
      pool                 = id
      node_class           = pool.node_class
      deployment_id        = var.deployment_id
      ownership            = local.ownership[id]
      compartment_id       = var.compartment_id
      availability_domains = pool.availability_domains
      shape                = pool.shape
      ocpus                = pool.ocpus
      memory_in_gbs        = pool.memory_in_gbs
      image_id             = pool.image_id
      subnet_id            = oci_core_subnet.workers.id
      boot_volume_size_gb  = pool.boot_volume_size_gb
      preemptible          = pool.preemptible
      vcpus                = pool.vcpus
      memory_mib           = pool.memory_mib
      bootstrap_memory_mib = coalesce(pool.bootstrap_memory_mib, pool.memory_mib)
      max_nodes            = pool.max_nodes
      architecture         = pool.architecture
      minimum_features     = coalesce(pool.minimum_features, pool.architecture == "arm64" ? ["asimd"] : ["avx2"])
      cpu_family           = pool.cpu_family
      reserved_mhz         = pool.reserved_mhz
      worker_image         = pool.worker_image
      assign_public_ip     = pool.assign_public_ip
    }
  }
}

output "adapter_config_pools" {
  description = "Ready-to-paste pools array for deploy/infra/oci/adapter.example.json."
  value = [
    for id, pool in var.pools : merge(
      {
        pool                = id
        nodeClass           = pool.node_class
        ownership           = local.ownership[id]
        availabilityDomains = pool.availability_domains
        shape               = pool.shape
        imageId             = pool.image_id
        subnetId            = oci_core_subnet.workers.id
        bootVolumeSizeInGBs = pool.boot_volume_size_gb
        preemptible         = pool.preemptible
        vcpus               = pool.vcpus
        memoryMiB           = pool.memory_mib
        bootstrapMemoryMiB  = coalesce(pool.bootstrap_memory_mib, pool.memory_mib)
        maxNodes            = pool.max_nodes
        architecture        = pool.architecture
        minimumFeatures     = coalesce(pool.minimum_features, pool.architecture == "arm64" ? ["asimd"] : ["avx2"])
        reservedMHz         = pool.reserved_mhz
        workerImage         = pool.worker_image
        assignPublicIp      = pool.assign_public_ip
      },
      pool.ocpus != null ? { ocpus = pool.ocpus } : {},
      pool.memory_in_gbs != null ? { memoryInGBs = pool.memory_in_gbs } : {},
      pool.cpu_family != null ? { cpuFamily = pool.cpu_family } : {},
      var.ssh_authorized_keys != null ? { sshAuthorizedKeys = var.ssh_authorized_keys } : {},
    )
  ]
}
