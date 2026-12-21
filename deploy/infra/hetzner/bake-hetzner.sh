#!/usr/bin/env bash
# Prepare a clean Ubuntu 24.04 Hetzner Cloud builder VM before taking a Hetzner snapshot.
# Installs Docker Engine, iptables, curl, jq and unzip, runs deploy/infra/common/bake.sh to install checksum-pinned
# Nomad and pre-pull the immutable LAB_WORKER_IMAGE, then cleans cloud-init state so the snapshot boots cleanly.
#
# Usage on the builder VM (x86_64 for CX/CPX/CCX, or arm64 for CAX):
#   LAB_WORKER_IMAGE=europe-north1-docker.pkg.dev/.../lab-worker@sha256:... sudo -E bash deploy/infra/hetzner/bake-hetzner.sh
set -euo pipefail
: "${LAB_WORKER_IMAGE:?immutable OCI image digest required}"
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"

export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq ca-certificates curl gnupg iptables jq unzip

if ! command -v docker > /dev/null 2>&1; then
  install -m 0755 -d /etc/apt/keyrings
  curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
  chmod a+r /etc/apt/keyrings/docker.asc
  arch="$(dpkg --print-architecture)"
  # shellcheck disable=SC1091
  codename="$(. /etc/os-release && printf '%s' "$VERSION_CODENAME")"
  printf 'deb [arch=%s signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu %s stable\n' \
    "$arch" "$codename" > /etc/apt/sources.list.d/docker.list
  apt-get update -qq
  apt-get install -y -qq docker-ce docker-ce-cli containerd.io
fi
systemctl enable --now docker

LAB_WORKER_IMAGE="$LAB_WORKER_IMAGE" bash "$root/deploy/infra/common/bake.sh"

# Clean instance-specific state so Hetzner snapshots boot cleanly with cloud-init.
cloud-init clean --logs --seed
rm -rf /var/lib/nomad /etc/eignex-lab /tmp/* /var/tmp/*
sync
echo "Hetzner snapshot builder is ready. Power off this VM and create a snapshot in Hetzner Console or with hcloud."
