provider "oci" {
  region = var.region
}

locals {
  prefix = "lab-${substr(var.deployment_id, 0, 20)}"
  ownership = {
    for id, _ in var.pools : id => "eignex-${substr(sha256("${var.deployment_id}/${id}"), 0, 16)}"
  }
  common_tags = {
    "eignex-managed"    = "true"
    "eignex-deployment" = var.deployment_id
  }
}

check "pool_vcpu_budget" {
  assert {
    condition     = alltrue([for _, pool in var.pools : pool.max_nodes * pool.vcpus <= var.max_vcpus])
    error_message = "Each pool's max_nodes * vcpus must stay within max_vcpus."
  }
}

check "tenancy_required_for_iam_or_quotas" {
  assert {
    condition     = (!var.create_iam_policy && length(var.quota_statements) == 0) || var.tenancy_ocid != ""
    error_message = "tenancy_ocid is required when create_iam_policy is true or quota_statements is non-empty."
  }
}

resource "oci_core_vcn" "workers" {
  compartment_id = var.compartment_id
  cidr_blocks    = [var.vcn_cidr]
  display_name   = "${local.prefix}-vcn"
  dns_label      = var.vcn_dns_label
  freeform_tags  = local.common_tags
}

resource "oci_core_internet_gateway" "workers" {
  compartment_id = var.compartment_id
  vcn_id         = oci_core_vcn.workers.id
  display_name   = "${local.prefix}-igw"
  enabled        = true
  freeform_tags  = local.common_tags
}

resource "oci_core_route_table" "workers" {
  compartment_id = var.compartment_id
  vcn_id         = oci_core_vcn.workers.id
  display_name   = "${local.prefix}-rt"
  freeform_tags  = local.common_tags

  route_rules {
    network_entity_id = oci_core_internet_gateway.workers.id
    destination       = "0.0.0.0/0"
    destination_type  = "CIDR_BLOCK"
    description       = "Outbound internet access for disposable workers"
  }
}

# Disposable workers require outbound access only (Nomad RPC 4647, HTTPS 443, DNS 53, NTP 123).
# Zero ingress rules are configured, blocking all unsolicited inbound traffic.
resource "oci_core_security_list" "workers" {
  compartment_id = var.compartment_id
  vcn_id         = oci_core_vcn.workers.id
  display_name   = "${local.prefix}-outbound-only"
  freeform_tags  = local.common_tags

  egress_security_rules {
    protocol         = "6"
    destination      = "0.0.0.0/0"
    destination_type = "CIDR_BLOCK"
    stateless        = false
    description      = "HTTPS (coordinator worker API, container registry, signed input store)"
    tcp_options {
      min = 443
      max = 443
    }
  }

  egress_security_rules {
    protocol         = "6"
    destination      = "0.0.0.0/0"
    destination_type = "CIDR_BLOCK"
    stateless        = false
    description      = "Nomad mTLS RPC to lab controller"
    tcp_options {
      min = 4647
      max = 4647
    }
  }

  egress_security_rules {
    protocol         = "17"
    destination      = "0.0.0.0/0"
    destination_type = "CIDR_BLOCK"
    stateless        = false
    description      = "DNS over UDP"
    udp_options {
      min = 53
      max = 53
    }
  }

  egress_security_rules {
    protocol         = "6"
    destination      = "0.0.0.0/0"
    destination_type = "CIDR_BLOCK"
    stateless        = false
    description      = "DNS over TCP"
    tcp_options {
      min = 53
      max = 53
    }
  }

  egress_security_rules {
    protocol         = "17"
    destination      = "0.0.0.0/0"
    destination_type = "CIDR_BLOCK"
    stateless        = false
    description      = "NTP time synchronization"
    udp_options {
      min = 123
      max = 123
    }
  }
}

resource "oci_core_subnet" "workers" {
  compartment_id             = var.compartment_id
  vcn_id                     = oci_core_vcn.workers.id
  cidr_block                 = var.subnet_cidr
  display_name               = "${local.prefix}-subnet"
  dns_label                  = var.subnet_dns_label
  route_table_id             = oci_core_route_table.workers.id
  security_list_ids          = [oci_core_security_list.workers.id]
  prohibit_public_ip_on_vnic = false
  prohibit_internet_ingress  = false
  freeform_tags              = local.common_tags
}

# Optional least-privilege IAM group and compartment-scoped policy for the capacity adapter and expiry watchdog.
resource "oci_identity_group" "capacity_adapter" {
  count          = var.create_iam_policy ? 1 : 0
  compartment_id = var.tenancy_ocid
  name           = "${local.prefix}-capacity-adapter"
  description    = "Least-privilege group for eignex-lab OCI capacity adapter and expiry watchdog"
  freeform_tags  = local.common_tags
}

resource "oci_identity_policy" "capacity_adapter" {
  count          = var.create_iam_policy ? 1 : 0
  compartment_id = var.compartment_id
  name           = "${local.prefix}-capacity-adapter"
  description    = "Restricts eignex-lab capacity adapter to Compute instances in this compartment only"
  freeform_tags  = local.common_tags
  statements = [
    "Allow group ${oci_identity_group.capacity_adapter[0].name} to manage instances in compartment id ${var.compartment_id}",
    "Allow group ${oci_identity_group.capacity_adapter[0].name} to use subnets in compartment id ${var.compartment_id}",
    "Allow group ${oci_identity_group.capacity_adapter[0].name} to use vnics in compartment id ${var.compartment_id}",
    "Allow group ${oci_identity_group.capacity_adapter[0].name} to use network-security-groups in compartment id ${var.compartment_id}",
    "Allow group ${oci_identity_group.capacity_adapter[0].name} to read instance-images in compartment id ${var.compartment_id}",
  ]
}

# Optional hard cloud-side compartment quotas (for example to cap OCPUs on PAYG accounts).
resource "oci_limits_quota" "workers" {
  count          = length(var.quota_statements) > 0 ? 1 : 0
  compartment_id = var.tenancy_ocid
  name           = "${local.prefix}-compute-quota"
  description    = "Hard compute quota for eignex-lab worker compartment"
  statements     = var.quota_statements
  freeform_tags  = local.common_tags
}
