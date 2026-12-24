# The worker image's toolchain base: JDK, system libraries, oneMKL (amd64), MiniZinc 2.11.1 and the full reference solver
# suite (Z3 5.5.0, cvc5 1.5.0, HiGHS 1.16.1, Kissat 4.0.5, clasp 3.4.2, SCIP 10.1.0, and the XCSP3 cp-sat Python venv).
# It changes only when this file does, so worker releases reuse its layers and a node that already holds them downloads
# only the release layer. .github/workflows/worker-base.yml publishes it as one multi-architecture image, tag
# base-<hash of this file>, and worker.Dockerfile starts FROM that image by digest.
FROM eclipse-temurin@sha256:ba0f0e1a33864105e1d454e88105c617ab40f71062db1f306bf58be32a3f8e5e
RUN apt-get update && apt-get install -y --no-install-recommends git time perl util-linux zstd xz-utils bzip2 libopenblas0-pthread libopenblas-dev libgomp1 ca-certificates python3 python3-venv && rm -rf /var/lib/apt/lists/*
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
# MiniZinc 2.11.1 and bundled solvers (Chuffed 0.14.0, Gecode 6.6.2, HiGHS 1.16.1, OR-Tools CP-SAT 9.15), amd64 + arm64.
# Register /opt/minizinc/lib via ldconfig rather than LD_LIBRARY_PATH so other bundled tools (e.g. ortools's RUNPATH)
# keep their own private shared libraries. Checkers never invoke these solvers.
COPY --from=ghcr.io/minizinc/minizinc:2.11.1-dist@sha256:c0357f3545e6fc2b012147d1aaf52a3e342cbe100e048ec959b774fbcf8c2912 /opt/minizinc /opt/minizinc
ENV PATH=/opt/minizinc/bin:/opt/scip/bin:$PATH
RUN echo /opt/minizinc/lib > /etc/ld.so.conf.d/minizinc.conf && ldconfig && minizinc --version && minizinc --solvers
# Prebuilt reference solvers for amd64 and arm64: Z3 5.5.0, cvc5 1.5.0, HiGHS 1.16.1, SCIP 10.1.0.
# Every download is pinned by SHA-256 so an upstream change fails the build rather than being trusted.
RUN set -eu; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in \
      amd64) \
        z3_whl="z3_solver-5.5.0.0-py3-none-manylinux_2_27_x86_64.whl"; z3_sha="fd14a8733748c4e5a6f8aa458ab592753436c97ee0900a17bcfd6f618bc7d060"; \
        cvc5_zip="cvc5-Linux-x86_64-static.zip"; cvc5_sha="1627d6a1debbb64d1f7ae3659233d8e14e1ac53db22c1f4e5663da8972ddd6a6"; \
        highs_tgz="highs-1.16.1-x86_64-linux-gnu-static-mit.tar.gz"; highs_sha="c642f5d8115eed942be9a94f625eef05469a36a7bb93aeb7fb428a55bd906f5f"; \
        scip_tgz="scipoptsuite-10.1.0-glibc2_28-amd64.tgz"; scip_sha="330a884428af4d644370cdf36ba405b879a9e17341c5ad2646917ba8972767eb"; \
        ;; \
      arm64) \
        z3_whl="z3_solver-5.5.0.0-py3-none-manylinux_2_38_aarch64.whl"; z3_sha="c5b8e9128dc835a341ab603541e8439af2c8643ee90900f77dc37e8edd6442f4"; \
        cvc5_zip="cvc5-Linux-arm64-static.zip"; cvc5_sha="c45433d352b5ca1af8ccbccd222cc2e2fa4e7b0d83a7a86372e02e2d49883f7e"; \
        highs_tgz="highs-1.16.1-aarch64-linux-gnu-static-mit.tar.gz"; highs_sha="7a23faa7f65e3b0cbb48e07718a72f73cf369c13cdb5e3fbab3dadd1c2417e72"; \
        scip_tgz="scipoptsuite-10.1.0-glibc2_28-aarch64.tgz"; scip_sha="bd99d8cfb146c8e33e2b40eccbaac914d9f048e84169cbaa9a1ce063bc46c3e7"; \
        ;; \
      *) echo "unsupported architecture: $arch" >&2; exit 1 ;; \
    esac; \
    apt-get update && apt-get install -y --no-install-recommends curl unzip; \
    curl -fsSL -o /tmp/z3.whl "https://github.com/Z3Prover/z3/releases/download/z3-5.5.0/$z3_whl"; \
    echo "$z3_sha  /tmp/z3.whl" | sha256sum -c -; \
    unzip -p /tmp/z3.whl "z3_solver-5.5.0.0.data/data/bin/z3" > /usr/local/bin/z3; \
    chmod 0755 /usr/local/bin/z3; rm -f /tmp/z3.whl; \
    curl -fsSL -o /tmp/cvc5.zip "https://github.com/cvc5/cvc5/releases/download/cvc5-1.5.0/$cvc5_zip"; \
    echo "$cvc5_sha  /tmp/cvc5.zip" | sha256sum -c -; \
    unzip -p /tmp/cvc5.zip "*/bin/cvc5" > /usr/local/bin/cvc5; \
    chmod 0755 /usr/local/bin/cvc5; rm -f /tmp/cvc5.zip; \
    curl -fsSL -o /tmp/highs.tgz "https://github.com/ERGO-Code/HiGHS/releases/download/v1.16.1/$highs_tgz"; \
    echo "$highs_sha  /tmp/highs.tgz" | sha256sum -c -; \
    tar -xzO -f /tmp/highs.tgz bin/highs > /usr/local/bin/highs; \
    chmod 0755 /usr/local/bin/highs; rm -f /tmp/highs.tgz; \
    curl -fsSL -o /tmp/scip.tgz "https://github.com/scipopt/scip/releases/download/v10.1.0/$scip_tgz"; \
    echo "$scip_sha  /tmp/scip.tgz" | sha256sum -c -; \
    mkdir -p /opt/scip; \
    tar -xzf /tmp/scip.tgz -C /opt/scip --strip-components=1 scipoptsuite-10.1.0/bin/scip scipoptsuite-10.1.0/lib scipoptsuite-10.1.0/lib64; \
    find /opt/scip -name '*.a' -delete; rm -rf /opt/scip/lib/cmake /opt/scip/lib64/cmake /opt/scip/lib/pkgconfig /opt/scip/lib64/pkgconfig /tmp/scip.tgz; \
    apt-get purge -y --auto-remove curl unzip && rm -rf /var/lib/apt/lists/*; \
    z3 --version | grep -q '^Z3 version 5\.5\.0'; \
    cvc5 --version | grep -qE 'cvc5 (version )?1\.5\.0'; \
    highs --version | grep -q 'HiGHS version 1\.16\.1'; \
    scip --version | grep -q '^SCIP version 10\.1\.0'
# Source-built reference solvers for amd64 and arm64: Kissat 4.0.5 and clasp 3.4.2 (SHA-256 pinned).
RUN set -eu; \
    apt-get update && apt-get install -y --no-install-recommends curl build-essential cmake; \
    curl -fsSL -o /tmp/kissat.tar.gz https://github.com/arminbiere/kissat/archive/refs/tags/rel-4.0.5.tar.gz; \
    echo "85c90b2d66572a24b3e2a9e88b65de321c5aa2104f9af2e5b5ec028f458bb057  /tmp/kissat.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/kissat && tar -xzf /tmp/kissat.tar.gz -C /tmp/kissat --strip-components=1; \
    (cd /tmp/kissat && ./configure && make -j"$(nproc)" kissat && install -m 0755 build/kissat /usr/local/bin/kissat); \
    rm -rf /tmp/kissat /tmp/kissat.tar.gz; \
    curl -fsSL -o /tmp/clasp.tar.gz https://github.com/potassco/clasp/releases/download/v3.4.2/clasp-3.4.2-source.tar.gz; \
    echo "bd0f867612638606c51323e3758ef0d8dacd1a407e8c04eec9ab9ac5c624e2ae  /tmp/clasp.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/clasp && tar -xzf /tmp/clasp.tar.gz -C /tmp/clasp --strip-components=1; \
    cmake -S /tmp/clasp -B /tmp/clasp/build -DCMAKE_BUILD_TYPE=Release -DCLASP_BUILD_TESTS=OFF -DCLASP_BUILD_EXAMPLES=OFF; \
    cmake --build /tmp/clasp/build --target clasp -j"$(nproc)"; \
    install -m 0755 /tmp/clasp/build/bin/clasp /usr/local/bin/clasp; \
    rm -rf /tmp/clasp /tmp/clasp.tar.gz; \
    strip /usr/local/bin/kissat /usr/local/bin/clasp; \
    apt-get purge -y --auto-remove curl build-essential cmake && rm -rf /var/lib/apt/lists/*; \
    kissat --version | grep -q '^4\.0\.5$'; \
    clasp --version | grep -q 'clasp version 3\.4\.2'
# XCSP3 cp-sat Python runtime (CPMpy 1.1.1 + OR-Tools 9.15 + PyCSP3 2.6.1); worker.Dockerfile adds images/xcsp3-cpsat/solve.py.
RUN python3 -m venv /opt/xcsp3-cpsat \
    && /opt/xcsp3-cpsat/bin/pip install --no-cache-dir cpmpy==1.1.1 ortools==9.15.6755 pycsp3==2.6.1 \
    && /opt/xcsp3-cpsat/bin/python -c 'import importlib.metadata as m, cpmpy; from ortools.sat.python import cp_model; from pycsp3.parser.xparser import ParserXCSP3; print(m.version("cpmpy"), m.version("ortools"), m.version("pycsp3"))'
