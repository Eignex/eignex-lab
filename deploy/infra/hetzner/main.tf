provider "hcloud" {}

locals {
  prefix = "lab-${substr(var.deployment_id, 0, 20)}"
  ownership = {
    for id, _ in var.pools : id => "eignex-${substr(sha256("${var.deployment_id}/${id}"), 0, 16)}"
  }
}

check "pool_vcpu_budget" {
  assert {
    condition     = alltrue([for _, pool in var.pools : pool.max_nodes * pool.vcpus <= var.max_vcpus])
    error_message = "Each pool's max_nodes * vcpus must stay within max_vcpus."
  }
}

# Disposable workers require outbound access only (Nomad RPC 4647, HTTPS 443, DNS 53, NTP 123).
# Zero inbound rules are configured, blocking all unsolicited inbound traffic.
resource "hcloud_firewall" "workers" {
  name = "${local.prefix}-workers"
  labels = {
    "eignex-managed"    = "true"
    "eignex-deployment" = var.deployment_id
  }

  rule {
    direction       = "out"
    protocol        = "tcp"
    port            = "443"
    destination_ips = ["0.0.0.0/0", "::/0"]
    description     = "HTTPS (coordinator worker API, container registry, signed input store)"
  }

  rule {
    direction       = "out"
    protocol        = "tcp"
    port            = "4647"
    destination_ips = ["0.0.0.0/0", "::/0"]
    description     = "Nomad mTLS RPC to lab controller"
  }

  rule {
    direction       = "out"
    protocol        = "udp"
    port            = "53"
    destination_ips = ["0.0.0.0/0", "::/0"]
    description     = "DNS over UDP"
  }

  rule {
    direction       = "out"
    protocol        = "tcp"
    port            = "53"
    destination_ips = ["0.0.0.0/0", "::/0"]
    description     = "DNS over TCP"
  }

  rule {
    direction       = "out"
    protocol        = "udp"
    port            = "123"
    destination_ips = ["0.0.0.0/0", "::/0"]
    description     = "NTP time synchronization"
  }
}

resource "hcloud_network" "workers" {
  count    = var.create_network ? 1 : 0
  name     = "${local.prefix}-net"
  ip_range = var.network_cidr
  labels = {
    "eignex-managed"    = "true"
    "eignex-deployment" = var.deployment_id
  }
}

resource "hcloud_network_subnet" "workers" {
  count        = var.create_network ? 1 : 0
  network_id   = hcloud_network.workers[0].id
  type         = "cloud"
  network_zone = var.network_zone
  ip_range     = var.subnet_cidr
}
