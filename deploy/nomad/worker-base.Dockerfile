# The worker image's toolchain base: JDK, system libraries, oneMKL (amd64) and MiniZinc. It changes only when this file
# does, so worker releases reuse its layers and a node that already holds them downloads only the release layer.
# .github/workflows/worker-base.yml publishes it as one multi-architecture image, tag base-<hash of this file>, and
# worker.Dockerfile starts FROM that image by digest.
FROM eclipse-temurin@sha256:ba0f0e1a33864105e1d454e88105c617ab40f71062db1f306bf58be32a3f8e5e
RUN apt-get update && apt-get install -y --no-install-recommends git time perl util-linux zstd xz-utils bzip2 libopenblas0-pthread libopenblas-dev libgomp1 ca-certificates && rm -rf /var/lib/apt/lists/*
# oneMKL for BLAS comparisons, x86_64 only: Intel's redistributable runtime, registered with ld.so (/opt/intel/oneapi/redist/lib).
# Intel's signing keys are pinned by the file's SHA-256: a changed key file fails the build rather than being trusted.
RUN if [ "$(dpkg --print-architecture)" = amd64 ]; then \
      apt-get update && apt-get install -y --no-install-recommends curl gpg \
      && curl -fsSL -o /tmp/intel.pub https://apt.repos.intel.com/intel-gpg-keys/GPG-PUB-KEY-INTEL-SW-PRODUCTS.PUB \
      && echo "db932ba032a71f732dc415eef5f4f185fc7ae768487d7a357bc2772746b6c48c  /tmp/intel.pub" | sha256sum -c - \
      && gpg --dearmor -o /usr/share/keyrings/intel-oneapi.gpg /tmp/intel.pub && rm /tmp/intel.pub \
      && echo "deb [signed-by=/usr/share/keyrings/intel-oneapi.gpg] https://apt.repos.intel.com/oneapi all main" > /etc/apt/sources.list.d/oneapi.list \
      && apt-get update && apt-get install -y --no-install-recommends intel-oneapi-runtime-mkl=2026.2.0-881 \
      && apt-get purge -y --auto-remove curl gpg && rm -rf /var/lib/apt/lists/* \
      && ldconfig -p | grep -q libmkl_rt.so; \
    fi
RUN ldconfig -p | grep -q 'libopenblas.so '
# MiniZinc 2.10.1 and bundled reference solvers, for both amd64 and arm64. Checkers never invoke these solvers.
COPY --from=ghcr.io/minizinc/minizinc:2.10.1-dist@sha256:2c4fb9a528a194d78558b28edf7471f5a32752b87741abf8bc16cb1e85a04254 /opt/minizinc /opt/minizinc
ENV PATH=/opt/minizinc/bin:$PATH LD_LIBRARY_PATH=/opt/minizinc/lib
RUN minizinc --version && minizinc --solvers
