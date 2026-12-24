# Reference solver for MPS (MIP), LP (LP/QP) and AMPL NL (MINLP). SCIP 10.1.0 (Apache-2.0 since v8) reads all
# three natively, proves optima, and reports primal/dual bounds. Installed from the SHA-256 pinned official
# SCIPOptSuite release tarball (with SoPlex 8.1.0, Ipopt 3.14.20, PaPILO 3.0.2, AMPL/MP 4.0.4).
FROM debian:stable-slim
RUN set -eu; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in \
      amd64) scip_tgz="scipoptsuite-10.1.0-glibc2_28-amd64.tgz"; scip_sha="330a884428af4d644370cdf36ba405b879a9e17341c5ad2646917ba8972767eb" ;; \
      arm64) scip_tgz="scipoptsuite-10.1.0-glibc2_28-aarch64.tgz"; scip_sha="bd99d8cfb146c8e33e2b40eccbaac914d9f048e84169cbaa9a1ce063bc46c3e7" ;; \
      *) echo "unsupported architecture: $arch" >&2; exit 1 ;; \
    esac; \
    apt-get update && apt-get install -y --no-install-recommends ca-certificates curl; \
    curl -fsSL -o /tmp/scip.tgz "https://github.com/scipopt/scip/releases/download/v10.1.0/$scip_tgz"; \
    echo "$scip_sha  /tmp/scip.tgz" | sha256sum -c -; \
    mkdir -p /opt/scip; \
    tar -xzf /tmp/scip.tgz -C /opt/scip --strip-components=1 scipoptsuite-10.1.0/bin/scip scipoptsuite-10.1.0/lib scipoptsuite-10.1.0/lib64; \
    find /opt/scip -name '*.a' -delete; rm -rf /opt/scip/lib/cmake /opt/scip/lib64/cmake /opt/scip/lib/pkgconfig /opt/scip/lib64/pkgconfig /tmp/scip.tgz; \
    apt-get purge -y --auto-remove ca-certificates curl && rm -rf /var/lib/apt/lists/*; \
    /opt/scip/bin/scip --version | grep -q '^SCIP version 10\.1\.0'
ENV PATH=/opt/scip/bin:$PATH
# SCIP reads MPS from /dev/stdin (`docker run -i … -c "read /dev/stdin mps" -c optimize …`) and LP/NL via
# `/bin/sh` entrypoint staging to `/tmp/model.{lp,nl}`.
ENTRYPOINT ["scip"]
