# Build the distribution first with ./gradlew installDist. Publish to any OCI registry and use its resulting digest.
# The toolchain (JDK, system libraries, oneMKL, MiniZinc 2.11.1 with Choco 6.0.5 and Pumpkin 0.5.0, Z3 5.5.0,
# cvc5 1.5.0, Bitwuzla 0.11.1, OpenSMT 2.9.2, Yices2 2.8.0, HiGHS 1.16.1, SCIP 10.1.0, SHOT 2.0.0, Kissat 4.0.5,
# clasp 3.4.2, UWrMaxSat 2.0.6, RoundingSat, and the XCSP3 cp-sat venv) is the base image of
# deploy/nomad/worker-base.Dockerfile, published by .github/workflows/worker-base.yml as base-d60b5dafb2929806.
# Change the toolchain there and pin the new base's digest here; a release then adds only the layers below, and
# nodes reuse the base layers they already hold.
FROM europe-north1-docker.pkg.dev/eignex-lab-gcp/workers/eignex-lab-worker@sha256:c5dbab652a1f03b8dda10860180618dcdd1eb9e8067d3beb5bb9ec61edd62e98
ARG WORKER_RELEASE
RUN test -n "$WORKER_RELEASE"
ENV LAB_WORKER_RELEASE=$WORKER_RELEASE LAB_SUPERVISOR_SOCKET=/local/process.sock LAB_WORKER_LAUNCHER=/opt/lab/bin/eignex-lab
LABEL org.opencontainers.image.revision=$WORKER_RELEASE
COPY lab-app/build/install/eignex-lab/ /opt/lab/
COPY deploy/nomad/worker-entrypoint.sh /opt/lab/worker-entrypoint.sh
COPY images/xcsp3-cpsat/solve.py /opt/xcsp3-cpsat/solve.py
# The process supervisor runs from the launcher and starts every supervised command under /usr/bin/perl.
RUN chmod 0755 /opt/lab/worker-entrypoint.sh /opt/lab/bin/eignex-lab \
    && test -x /opt/lab/worker-entrypoint.sh && test -x /opt/lab/bin/eignex-lab && test -x /usr/bin/perl \
    && test -f /opt/xcsp3-cpsat/solve.py
ENTRYPOINT ["/opt/lab/worker-entrypoint.sh"]
