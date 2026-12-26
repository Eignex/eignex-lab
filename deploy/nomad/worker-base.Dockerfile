# The worker image's toolchain base: JDK, system libraries, oneMKL (amd64), MiniZinc 2.11.1 (with Chuffed, Gecode,
# HiGHS, OR-Tools CP-SAT, Choco 6.0.5, and Pumpkin 0.5.0) and the full reference solver suite (Z3 5.5.0, cvc5 1.5.0,
# Bitwuzla 0.11.1, OpenSMT 2.9.2, Yices2 2.8.0, HiGHS 1.16.1, Kissat 4.0.5, clasp 3.4.2, UWrMaxSat 2.0.6,
# RoundingSat, SCIP 10.1.0, SHOT 2.0.0, Choco 6.0.5, and the XCSP3 cp-sat Python venv).
# It changes only when this file does, so worker releases reuse its layers and a node that already holds them downloads
# only the release layer. .github/workflows/worker-base.yml publishes it as one multi-architecture image, tag
# base-<hash of this file>, and worker.Dockerfile starts FROM that image by digest.

# Stage 1: Build Pumpkin 0.5.0 (Rust) for MiniZinc FlatZinc.
FROM rust@sha256:47145dcd375f5f2a29b245a79009b5a341c6001cf42e9bff5f5e5ab9f4abf16a AS pumpkin-builder
RUN set -eu; \
    apt-get update && apt-get install -y --no-install-recommends curl git build-essential ca-certificates && rm -rf /var/lib/apt/lists/*; \
    curl -fsSL -o /tmp/pumpkin.tar.gz https://github.com/ConSol-Lab/Pumpkin/archive/refs/tags/pumpkin-solver-v0.5.0.tar.gz; \
    echo "ed3e8005234027b0b5094fe4e09ea28f4ebea5ec1bc7c21be632f3b5894fbe63  /tmp/pumpkin.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/pumpkin && tar -xzf /tmp/pumpkin.tar.gz -C /tmp/pumpkin --strip-components=1; \
    (cd /tmp/pumpkin && cargo build --locked -p pumpkin-solver --release); \
    mkdir -p /out/pumpkin; \
    install -m 0755 /tmp/pumpkin/target/release/pumpkin-solver /out/pumpkin/pumpkin-solver; \
    strip /out/pumpkin/pumpkin-solver; \
    cp -r /tmp/pumpkin/minizinc/lib /out/pumpkin/lib; \
    cp /tmp/pumpkin/minizinc/pumpkin.msc /out/pumpkin/pumpkin.msc; \
    rm -rf /tmp/pumpkin /tmp/pumpkin.tar.gz

# Stage 2: Build C/C++ source solvers against the exact target Ubuntu 24.04 glibc/ABI.
FROM eclipse-temurin@sha256:ba0f0e1a33864105e1d454e88105c617ab40f71062db1f306bf58be32a3f8e5e AS cpp-builder
RUN apt-get update && apt-get install -y --no-install-recommends \
      curl ca-certificates build-essential cmake autoconf automake libtool gperf flex bison \
      libgmp-dev libmpfr-dev libboost-dev libboost-iostreams-dev zlib1g-dev libbz2-dev pkg-config \
    && rm -rf /var/lib/apt/lists/* \
    && mkdir -p /out/bin

# Kissat 4.0.5 and clasp 3.4.2
RUN set -eu; \
    curl -fsSL -o /tmp/kissat.tar.gz https://github.com/arminbiere/kissat/archive/refs/tags/rel-4.0.5.tar.gz; \
    echo "85c90b2d66572a24b3e2a9e88b65de321c5aa2104f9af2e5b5ec028f458bb057  /tmp/kissat.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/kissat && tar -xzf /tmp/kissat.tar.gz -C /tmp/kissat --strip-components=1; \
    (cd /tmp/kissat && ./configure && make -j"$(nproc)" kissat && install -m 0755 build/kissat /out/bin/kissat); \
    rm -rf /tmp/kissat /tmp/kissat.tar.gz; \
    curl -fsSL -o /tmp/clasp.tar.gz https://github.com/potassco/clasp/releases/download/v3.4.2/clasp-3.4.2-source.tar.gz; \
    echo "bd0f867612638606c51323e3758ef0d8dacd1a407e8c04eec9ab9ac5c624e2ae  /tmp/clasp.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/clasp && tar -xzf /tmp/clasp.tar.gz -C /tmp/clasp --strip-components=1; \
    cmake -S /tmp/clasp -B /tmp/clasp/build -DCMAKE_BUILD_TYPE=Release -DCLASP_BUILD_TESTS=OFF -DCLASP_BUILD_EXAMPLES=OFF; \
    cmake --build /tmp/clasp/build --target clasp -j"$(nproc)"; \
    install -m 0755 /tmp/clasp/build/bin/clasp /out/bin/clasp; \
    rm -rf /tmp/clasp /tmp/clasp.tar.gz

# OpenSMT 2.9.2
RUN set -eu; \
    curl -fsSL -o /tmp/opensmt.tar.gz https://github.com/usi-verification-and-security/opensmt/archive/refs/tags/v2.9.2.tar.gz; \
    echo "a8a632e0853ec038f6d16c295f229a4d4d811a545288bc72efdbbd17dfd0b7d2  /tmp/opensmt.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/opensmt && tar -xzf /tmp/opensmt.tar.gz -C /tmp/opensmt --strip-components=1; \
    sed -i 's/${OPENSMT_GIT_DESCRIPTION}/v2.9.2/' /tmp/opensmt/src/bin/CMakeLists.txt; \
    cmake -S /tmp/opensmt -B /tmp/opensmt/build -DCMAKE_BUILD_TYPE=Release -DPACKAGE_TESTS=OFF -DBUILD_SHARED_LIBS=OFF; \
    cmake --build /tmp/opensmt/build --target OpenSMT-bin -j"$(nproc)"; \
    install -m 0755 /tmp/opensmt/build/opensmt /out/bin/opensmt; \
    rm -rf /tmp/opensmt /tmp/opensmt.tar.gz

# Yices2 2.8.0 with MCSAT (libpoly + CUDD), built from official release tarballs.
RUN set -eu; \
    mkdir -p /tmp/yices-deps /tmp/yices-build; \
    curl -fsSL -o /tmp/libpoly.tar.gz https://github.com/SRI-CSL/yices2/releases/download/yices-2.8.0/libpoly-c342ff1ad2f0-yices-release.tar.gz; \
    echo "315a986f89ea6e1ff5ea6d53965e644491062666ec8c62fa2f2fdd5799cd1abf  /tmp/libpoly.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/yices-build/libpoly && tar -xzf /tmp/libpoly.tar.gz -C /tmp/yices-build/libpoly --strip-components=1; \
    cmake -S /tmp/yices-build/libpoly -B /tmp/yices-build/libpoly/build \
      -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX=/tmp/yices-deps -DCMAKE_INSTALL_LIBDIR=lib \
      -DLIBPOLY_BUILD_PYTHON_API=OFF -DLIBPOLY_BUILD_STATIC=ON -DLIBPOLY_BUILD_STATIC_PIC=OFF -DCMAKE_POSITION_INDEPENDENT_CODE=ON; \
    cmake --build /tmp/yices-build/libpoly/build -j"$(nproc)"; \
    cmake --install /tmp/yices-build/libpoly/build; \
    curl -fsSL -o /tmp/cudd.tar.gz https://github.com/SRI-CSL/yices2/releases/download/yices-2.8.0/cudd-f54f53330364.tar.gz; \
    echo "ae876b13ae552d15574a0347f2dd47c04ffad173f805b39bde6e5d9693255b36  /tmp/cudd.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/yices-build/cudd && tar -xzf /tmp/cudd.tar.gz -C /tmp/yices-build/cudd --strip-components=1; \
    (cd /tmp/yices-build/cudd && ./configure --prefix=/tmp/yices-deps --disable-shared --enable-static --with-pic && make -j"$(nproc)" && make install); \
    curl -fsSL -o /tmp/yices2.tar.gz https://github.com/SRI-CSL/yices2/releases/download/yices-2.8.0/yices-2.8.0-src.tar.gz; \
    echo "6cd12c21e684744c890ea071b070ad40f4ae9286621cbffc9633b6c75281033e  /tmp/yices2.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/yices-build/yices2 && tar -xzf /tmp/yices2.tar.gz -C /tmp/yices-build/yices2 --strip-components=1; \
    (cd /tmp/yices-build/yices2 && autoconf \
      && ./configure --enable-mcsat \
         --with-static-libpoly=/tmp/yices-deps/lib/libpoly.a --with-static-libpoly-include-dir=/tmp/yices-deps/include \
         CPPFLAGS="-I/tmp/yices-deps/include" LDFLAGS="-L/tmp/yices-deps/lib" \
      && make -j"$(nproc)" static-bin \
      && install -m 0755 build/*/static_bin/yices_smt2 /out/bin/yices-smt2); \
    rm -rf /tmp/yices-deps /tmp/yices-build /tmp/libpoly.tar.gz /tmp/cudd.tar.gz /tmp/yices2.tar.gz

# UWrMaxSat 2.0.6 (CaDiCaL 2.1.3 + MaxPre, single-threaded without SCIP side thread)
RUN set -eu; \
    mkdir -p /tmp/uwr/uwrmaxsat /tmp/uwr/cominisatps /tmp/uwr/cadical /tmp/uwr/maxpre; \
    curl -fsSL -o /tmp/uwrmaxsat.tar.gz https://github.com/marekpiotrow/UWrMaxSat/archive/refs/tags/v2.0.6.tar.gz; \
    echo "c0ee44b2f0daf97e0b7f4ec347d5e5c12cc08b9d860567fcda94f4371c3669bb  /tmp/uwrmaxsat.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/uwrmaxsat.tar.gz -C /tmp/uwr/uwrmaxsat --strip-components=1; \
    curl -fsSL -o /tmp/cominisatps.tar.gz https://github.com/marekpiotrow/cominisatps/archive/f5a634f34eaefee40c043c2ca8062471b07650fa.tar.gz; \
    echo "474346e5f9fa7c3d9d1f7f9c505f833eccc582709d996158d4f11d7bac16bd69  /tmp/cominisatps.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/cominisatps.tar.gz -C /tmp/uwr/cominisatps --strip-components=1; \
    (cd /tmp/uwr/cominisatps && rm -f core simp mtl utils && ln -s minisat/core minisat/simp minisat/mtl minisat/utils .); \
    curl -fsSL -o /tmp/cadical-uwr.tar.gz https://github.com/arminbiere/cadical/archive/refs/tags/rel-2.1.3.tar.gz; \
    echo "abfe890aa4ccda7b8449c7ad41acb113cfb8e7e8fbf5e49369075f9b00d70465  /tmp/cadical-uwr.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/cadical-uwr.tar.gz -C /tmp/uwr/cadical --strip-components=1; \
    (cd /tmp/uwr/cadical && patch -p1 < ../uwrmaxsat/cadical.patch && ./configure --no-contracts --no-tracing && make -j"$(nproc)"); \
    curl -fsSL -o /tmp/maxpre.tar.gz https://github.com/Laakeri/maxpre/archive/721f5dd129a7d50bda2d1b0d6729877ac1d3d768.tar.gz; \
    echo "c58e00ae9f86ee88d451e3692474d2aabfe4e80a4054ad82f6cd60b8e5a7f3ac  /tmp/maxpre.tar.gz" | sha256sum -c -; \
    tar -xzf /tmp/maxpre.tar.gz -C /tmp/uwr/maxpre --strip-components=1; \
    (cd /tmp/uwr/maxpre && sed -i 's/-g/-D NDEBUG/' src/Makefile && make -j"$(nproc)" lib); \
    (cd /tmp/uwr/uwrmaxsat && cp config.cadical config.mk && sed -i 's/^USESCIP?=.*/USESCIP?=/' config.mk \
      && make -j"$(nproc)" r && install -m 0755 build/release/bin/uwrmaxsat /out/bin/uwrmaxsat); \
    rm -rf /tmp/uwr /tmp/uwrmaxsat.tar.gz /tmp/cominisatps.tar.gz /tmp/cadical-uwr.tar.gz /tmp/maxpre.tar.gz

# RoundingSat (pinned master commit d4edbf7908a9) with SoPlex 7.1.6 and GMP
RUN set -eu; \
    curl -fsSL -o /tmp/roundingsat.tar.gz https://gitlab.com/MIAOresearch/software/roundingsat/-/archive/d4edbf7908a9bb951fd181940919e0f3ac7ab1ee/roundingsat-d4edbf7908a9bb951fd181940919e0f3ac7ab1ee.tar.gz; \
    echo "e5eca128fe70f9331553f3fc59f4769c899b8d64748e899087a61b8d070c5e2f  /tmp/roundingsat.tar.gz" | sha256sum -c -; \
    curl -fsSL -o /tmp/soplex-716.tar.gz https://github.com/scipopt/soplex/archive/refs/tags/release-716.tar.gz; \
    echo "f031d60e7ad9a575393b04083c2914fb71a9886ba70ae77931c5a46c76b85ae4  /tmp/soplex-716.tar.gz" | sha256sum -c -; \
    mkdir -p /tmp/roundingsat && tar -xzf /tmp/roundingsat.tar.gz -C /tmp/roundingsat --strip-components=1; \
    printf '\nadd_compile_definitions(GIT_BRANCH="master" GIT_COMMIT_HASH="d4edbf7908a9bb951fd181940919e0f3ac7ab1ee")\n' >> /tmp/roundingsat/CMakeLists.txt; \
    cmake -S /tmp/roundingsat -B /tmp/roundingsat/build \
      -DCMAKE_BUILD_TYPE=Release -Dsoplex=ON -Dsoplex_pkg=/tmp/soplex-716.tar.gz -Dgmp=ON; \
    cmake --build /tmp/roundingsat/build --target roundingsat -j"$(nproc)"; \
    install -m 0755 /tmp/roundingsat/build/roundingsat /out/bin/roundingsat; \
    rm -rf /tmp/roundingsat /tmp/roundingsat.tar.gz /tmp/soplex-716.tar.gz; \
    strip /out/bin/*

# Stage 3: Final worker-base image
FROM eclipse-temurin@sha256:ba0f0e1a33864105e1d454e88105c617ab40f71062db1f306bf58be32a3f8e5e
RUN apt-get update && apt-get install -y --no-install-recommends \
      git time perl util-linux zstd xz-utils bzip2 \
      libopenblas0-pthread libopenblas-dev libgomp1 libgmp10 libgmpxx4ldbl libmpfr6 libboost-iostreams1.83.0 \
      ca-certificates python3 python3-venv \
    && rm -rf /var/lib/apt/lists/*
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
ENV PATH=/opt/minizinc/bin:/opt/scip/bin:/opt/shot:$PATH
RUN echo /opt/minizinc/lib > /etc/ld.so.conf.d/minizinc.conf && ldconfig && minizinc --version && minizinc --solvers
# Prebuilt reference solvers for amd64 and arm64: Z3 5.5.0, cvc5 1.5.0, Bitwuzla 0.11.1, HiGHS 1.16.1, SCIP 10.1.0,
# SHOT 2.0.0, and Choco-solver 6.0.5 (MiniZinc FlatZinc + XCSP3).
# Every download is pinned by SHA-256 so an upstream change fails the build rather than being trusted.
RUN set -eu; \
    arch="$(dpkg --print-architecture)"; \
    case "$arch" in \
      amd64) \
        z3_whl="z3_solver-5.5.0.0-py3-none-manylinux_2_27_x86_64.whl"; z3_sha="fd14a8733748c4e5a6f8aa458ab592753436c97ee0900a17bcfd6f618bc7d060"; \
        cvc5_zip="cvc5-Linux-x86_64-static.zip"; cvc5_sha="1627d6a1debbb64d1f7ae3659233d8e14e1ac53db22c1f4e5663da8972ddd6a6"; \
        bitwuzla_zip="Bitwuzla-Linux-x86_64-static.zip"; bitwuzla_sha="d826fd0ea337f30f988657b44ce3e4867fc81f093f54c8b92178093fad3b4cbb"; \
        highs_tgz="highs-1.16.1-x86_64-linux-gnu-static-mit.tar.gz"; highs_sha="c642f5d8115eed942be9a94f625eef05469a36a7bb93aeb7fb428a55bd906f5f"; \
        scip_tgz="scipoptsuite-10.1.0-glibc2_28-amd64.tgz"; scip_sha="330a884428af4d644370cdf36ba405b879a9e17341c5ad2646917ba8972767eb"; \
        shot_tgz="SHOT-2.0.0-linux-x86_64.tar.gz"; shot_sha="6ffa34c28b66f58b0760e2f241e9348a4f354ffcd2f2d92cb7f5e15fe2e7a31d"; \
        ;; \
      arm64) \
        z3_whl="z3_solver-5.5.0.0-py3-none-manylinux_2_38_aarch64.whl"; z3_sha="c5b8e9128dc835a341ab603541e8439af2c8643ee90900f77dc37e8edd6442f4"; \
        cvc5_zip="cvc5-Linux-arm64-static.zip"; cvc5_sha="c45433d352b5ca1af8ccbccd222cc2e2fa4e7b0d83a7a86372e02e2d49883f7e"; \
        bitwuzla_zip="Bitwuzla-Linux-arm64-static.zip"; bitwuzla_sha="e44163ff95be98cbaf787990db9a38a7076e2b84dbdafda9007c366e6e031ddd"; \
        highs_tgz="highs-1.16.1-aarch64-linux-gnu-static-mit.tar.gz"; highs_sha="7a23faa7f65e3b0cbb48e07718a72f73cf369c13cdb5e3fbab3dadd1c2417e72"; \
        scip_tgz="scipoptsuite-10.1.0-glibc2_28-aarch64.tgz"; scip_sha="bd99d8cfb146c8e33e2b40eccbaac914d9f048e84169cbaa9a1ce063bc46c3e7"; \
        shot_tgz="SHOT-2.0.0-linux-aarch64.tar.gz"; shot_sha="95d63f95f4f1e028e1ae3ccf09e76c20204cb17f27b94aec30e5751acefe0205"; \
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
    curl -fsSL -o /tmp/bitwuzla.zip "https://github.com/bitwuzla/bitwuzla/releases/download/0.11.1/$bitwuzla_zip"; \
    echo "$bitwuzla_sha  /tmp/bitwuzla.zip" | sha256sum -c -; \
    unzip -p /tmp/bitwuzla.zip "*/bin/bitwuzla" > /usr/local/bin/bitwuzla; \
    chmod 0755 /usr/local/bin/bitwuzla; rm -f /tmp/bitwuzla.zip; \
    curl -fsSL -o /tmp/highs.tgz "https://github.com/ERGO-Code/HiGHS/releases/download/v1.16.1/$highs_tgz"; \
    echo "$highs_sha  /tmp/highs.tgz" | sha256sum -c -; \
    tar -xzO -f /tmp/highs.tgz bin/highs > /usr/local/bin/highs; \
    chmod 0755 /usr/local/bin/highs; rm -f /tmp/highs.tgz; \
    curl -fsSL -o /tmp/scip.tgz "https://github.com/scipopt/scip/releases/download/v10.1.0/$scip_tgz"; \
    echo "$scip_sha  /tmp/scip.tgz" | sha256sum -c -; \
    mkdir -p /opt/scip; \
    tar -xzf /tmp/scip.tgz -C /opt/scip --strip-components=1 scipoptsuite-10.1.0/bin/scip scipoptsuite-10.1.0/lib scipoptsuite-10.1.0/lib64; \
    find /opt/scip -name '*.a' -delete; rm -rf /opt/scip/lib/cmake /opt/scip/lib64/cmake /opt/scip/lib/pkgconfig /opt/scip/lib64/pkgconfig /tmp/scip.tgz; \
    curl -fsSL -o /tmp/shot.tgz "https://github.com/coin-or/SHOT/releases/download/v2.0.0/$shot_tgz"; \
    echo "$shot_sha  /tmp/shot.tgz" | sha256sum -c -; \
    mkdir -p /opt/shot; \
    tar -xzf /tmp/shot.tgz -C /opt/shot --strip-components=1; \
    rm -rf /opt/shot/licenses /tmp/shot.tgz; \
    echo /opt/shot > /etc/ld.so.conf.d/shot.conf && ldconfig; \
    ln -sf /opt/shot/SHOT /usr/local/bin/shot; \
    mkdir -p /opt/choco; \
    curl -fsSL -o /opt/choco/choco-solver-6.0.5-light.jar https://github.com/chocoteam/choco-solver/releases/download/v6.0.5/choco-solver-6.0.5-light.jar; \
    echo "81f795bd8633d65abc008e7771127c99b66a836f98ade598d784566303dc7396  /opt/choco/choco-solver-6.0.5-light.jar" | sha256sum -c -; \
    curl -fsSL -o /tmp/choco-src.tgz https://github.com/chocoteam/choco-solver/archive/refs/tags/v6.0.5.tar.gz; \
    echo "7d93f78349071ed16e0b2d30ed308d378d117a2f1acc580c48916eccd9d15737  /tmp/choco-src.tgz" | sha256sum -c -; \
    tar -xzf /tmp/choco-src.tgz -C /opt/choco --strip-components=5 choco-solver-6.0.5/parsers/src/main/minizinc/mzn_lib choco-solver-6.0.5/parsers/src/main/minizinc/fzn-choco.py choco-solver-6.0.5/parsers/src/main/minizinc/choco.msc; \
    rm -f /tmp/choco-src.tgz; \
    python3 -c 'import json, pathlib; p = pathlib.Path("/opt/choco/fzn-choco.py"); t = p.read_text(); t = t.replace("JVM_ARGS = '\''-server -Xss64M -Xms2G -Xmx8G -XX:NewSize=512M'\''", "JVM_ARGS = '\''-server -Xss64M -Xms256M -Xmx2G'\''"); t = t.replace("os.system(cmd)", "import shlex; os.execvp(\"java\", shlex.split(cmd))"); p.write_text(t); m = pathlib.Path("/opt/choco/choco.msc"); d = json.loads(m.read_text()); d["executable"] = "/opt/choco/fzn-choco.sh"; d["mznlib"] = "/opt/choco/mzn_lib"; d["tags"] = ["cp", "int", "choco"]; pathlib.Path("/opt/minizinc/share/minizinc/solvers/choco.msc").write_text(json.dumps(d, indent=2) + "\n")'; \
    printf '%s\n' '#!/bin/sh' '# choco-solver-6.0.5-light.jar sha256=81f795bd8633d65abc008e7771127c99b66a836f98ade598d784566303dc7396' 'export CHOCO_JAR=/opt/choco/choco-solver-6.0.5-light.jar' 'exec python3 /opt/choco/fzn-choco.py -lcg "$@"' > /opt/choco/fzn-choco.sh; \
    chmod 0755 /opt/choco/fzn-choco.sh /opt/choco/fzn-choco.py; \
    apt-get purge -y --auto-remove curl unzip && rm -rf /var/lib/apt/lists/*
COPY --from=cpp-builder /out/bin/ /usr/local/bin/
COPY --from=pumpkin-builder /out/pumpkin /opt/pumpkin
RUN python3 -c 'import json, pathlib; pathlib.Path("/opt/minizinc/share/minizinc/solvers/pumpkin.msc").write_text(json.dumps({"id": "nl.tudelft.algorithmics.pumpkin", "name": "Pumpkin", "version": "0.5.0", "executable": "/opt/pumpkin/pumpkin-solver", "mznlib": "/opt/pumpkin/lib", "tags": ["cp", "lcg", "int", "pumpkin"], "stdFlags": ["-v", "-f", "-r", "-t", "-s", "-a"], "supportsMzn": False, "supportsFzn": True, "needsSolns2Out": True, "isGUIApplication": False}, indent=2) + "\n")' \
    && z3 --version | grep -q '^Z3 version 5\.5\.0' \
    && cvc5 --version | grep -qE 'cvc5 (version )?1\.5\.0' \
    && bitwuzla --version | grep -q '^0\.11\.1$' \
    && opensmt --version 2>&1 | grep -q '2\.9\.2' \
    && yices-smt2 --version | grep -q '^Yices 2\.8\.0' \
    && highs --version | grep -q 'HiGHS version 1\.16\.1' \
    && kissat --version | grep -q '^4\.0\.5$' \
    && clasp --version | grep -q 'clasp version 3\.4\.2' \
    && uwrmaxsat -h 2>&1 | grep -q 'UWrMaxSat version 2\.0\.6' \
    && roundingsat --help 2>&1 | grep -q 'Usage: roundingsat' \
    && scip --version | grep -q '^SCIP version 10\.1\.0' \
    && SHOT --help 2>&1 | grep -q 'SHOT' \
    && /opt/pumpkin/pumpkin-solver --version | grep -q '0\.5\.0' \
    && minizinc --solvers | grep -q 'org.choco.choco' \
    && minizinc --solvers | grep -q 'nl.tudelft.algorithmics.pumpkin'
# XCSP3 cp-sat Python runtime (CPMpy 1.1.1 + OR-Tools 9.15 + PyCSP3 2.6.1); worker.Dockerfile adds images/xcsp3-cpsat/solve.py.
RUN python3 -m venv /opt/xcsp3-cpsat \
    && /opt/xcsp3-cpsat/bin/pip install --no-cache-dir cpmpy==1.1.1 ortools==9.15.6755 pycsp3==2.6.1 \
    && /opt/xcsp3-cpsat/bin/python -c 'import importlib.metadata as m, cpmpy; from ortools.sat.python import cp_model; from pycsp3.parser.xparser import ParserXCSP3; print(m.version("cpmpy"), m.version("ortools"), m.version("pycsp3"))'
