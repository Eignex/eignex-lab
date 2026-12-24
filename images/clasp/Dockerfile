# Reference solver for DIMACS (SAT/CSP), OPB (pseudo-boolean) and WCNF (MaxSAT). clasp 3.4.2 reads all three
# formats natively and is a strong Potassco solver — the JVM bench runs it per instance (memory-capped, like
# the xcsp3 container) and parses its `s`/`o` output. Built from the SHA-256 pinned upstream source tarball.
FROM debian:stable-slim AS builder
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl build-essential cmake \
    && rm -rf /var/lib/apt/lists/* \
    && curl -fsSL -o /tmp/clasp.tar.gz https://github.com/potassco/clasp/releases/download/v3.4.2/clasp-3.4.2-source.tar.gz \
    && echo "bd0f867612638606c51323e3758ef0d8dacd1a407e8c04eec9ab9ac5c624e2ae  /tmp/clasp.tar.gz" | sha256sum -c - \
    && mkdir -p /tmp/clasp && tar -xzf /tmp/clasp.tar.gz -C /tmp/clasp --strip-components=1 \
    && cmake -S /tmp/clasp -B /tmp/clasp/build -DCMAKE_BUILD_TYPE=Release -DCLASP_BUILD_TESTS=OFF -DCLASP_BUILD_EXAMPLES=OFF \
    && cmake --build /tmp/clasp/build --target clasp -j"$(nproc)" \
    && install -m 0755 /tmp/clasp/build/bin/clasp /usr/local/bin/clasp \
    && strip /usr/local/bin/clasp

FROM debian:stable-slim
COPY --from=builder /usr/local/bin/clasp /usr/local/bin/clasp
RUN clasp --version | grep -q 'clasp version 3\.4\.2'
# clasp reads the instance on stdin, so the JVM pipes it in (`docker run -i … --time-limit=N`); no bind
# mount. DIMACS goes in verbatim; OPB gets its `* #variable=` problem line synthesized first.
ENTRYPOINT ["clasp"]
