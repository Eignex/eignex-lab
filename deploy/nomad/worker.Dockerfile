# Build the distribution first with ./gradlew installDist. Publish to any OCI registry and use its resulting digest.
# The toolchain (JDK, system libraries, oneMKL, MiniZinc) is the base image of deploy/nomad/worker-base.Dockerfile,
# published by .github/workflows/worker-base.yml as base-97d96965d96bc0d4. Change the toolchain there and pin the new
# base's digest here; a release then adds only the layers below, and nodes reuse the base layers they already hold.
FROM europe-north1-docker.pkg.dev/eignex-lab-gcp/workers/eignex-lab-worker@sha256:c20f0ae5f1a132d86e40dae939a414f917f33e09e64224b7ea477fdd99502241
ARG WORKER_RELEASE
RUN test -n "$WORKER_RELEASE"
ENV LAB_WORKER_RELEASE=$WORKER_RELEASE LAB_SUPERVISOR_SOCKET=/local/process.sock LAB_WORKER_LAUNCHER=/opt/lab/bin/eignex-lab
LABEL org.opencontainers.image.revision=$WORKER_RELEASE
COPY lab-app/build/install/eignex-lab/ /opt/lab/
COPY deploy/nomad/worker-entrypoint.sh /opt/lab/worker-entrypoint.sh
# The process supervisor runs from the launcher and starts every supervised command under /usr/bin/perl.
RUN chmod 0755 /opt/lab/worker-entrypoint.sh /opt/lab/bin/eignex-lab \
    && test -x /opt/lab/worker-entrypoint.sh && test -x /opt/lab/bin/eignex-lab && test -x /usr/bin/perl
ENTRYPOINT ["/opt/lab/worker-entrypoint.sh"]
