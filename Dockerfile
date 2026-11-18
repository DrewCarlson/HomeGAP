# HomeGAP orchestrator image.
#
# Build the native binaries first (CI does this on a Linux runner):
#   ./gradlew linkReleaseExecutableLinuxX64 linkReleaseExecutableLinuxArm64
# then:  docker buildx build --platform linux/amd64,linux/arm64 -t homegap .
#
# The same image runs the orchestrator (`homegap run`, default), the mesh agent (`homegap mesh`),
# the sign-in (`homegap sign-in`) and the agent of a node (`homegap node-agent`).

# Lego orders the certificate of the nodes (see docs/configuration/certificates.md).
FROM docker.io/library/alpine:3.20 AS lego
ARG TARGETARCH
ARG LEGO_VERSION=5.6.0
# The SHA-256 of the Lego release archives. Change them together with LEGO_VERSION.
ARG LEGO_SHA256_AMD64=f02fc11b6f56b97e387fa7caa0268f86f5a336953b22458e6430e4651fea439a
ARG LEGO_SHA256_ARM64=34d87a6552d69390c4a4560237045c47713a8e148d899e16db0e97040894ed1f
RUN apk add --no-cache curl \
    && if [ "$TARGETARCH" = amd64 ]; then SUM="$LEGO_SHA256_AMD64"; else SUM="$LEGO_SHA256_ARM64"; fi \
    && curl -fsSL -o /tmp/lego.tar.gz "https://github.com/go-acme/lego/releases/download/v${LEGO_VERSION}/lego_v${LEGO_VERSION}_linux_${TARGETARCH}.tar.gz" \
    && echo "$SUM  /tmp/lego.tar.gz" | sha256sum -c - \
    && tar -xzf /tmp/lego.tar.gz -C /usr/local/bin lego

# The world map the dashboard and status page draw from (OpenStreetMap data via Protomaps, to zoom
# 6, about 45 MB), extracted once at build time; HomeGAP never fetches map data at runtime.
# PROTOMAPS_BUILD pins a daily build (e.g. 20261108.pmtiles); by default the newest is used.
FROM --platform=$BUILDPLATFORM docker.io/library/alpine:3.20 AS map
ARG PROTOMAPS_BUILD=
RUN apk add --no-cache bash curl
COPY tools/build-map.sh /src/tools/build-map.sh
RUN cd /src && PROTOMAPS_BUILD="$PROTOMAPS_BUILD" bash tools/build-map.sh tiles

# The documentation, served by the dashboard at /docs/ (the pages for this image's version).
FROM --platform=$BUILDPLATFORM docker.io/library/python:3.14-alpine AS docs
ARG VERSION=dev
COPY docs/requirements.txt /src/docs/requirements.txt
# mike only publishes the versioned site, and installs from git: leave it out here.
RUN grep -v '^mike' /src/docs/requirements.txt > /tmp/requirements.txt \
    && pip install --no-cache-dir -r /tmp/requirements.txt
COPY mkdocs.yml mkdocs.embedded.yml /src/
COPY docs /src/docs
COPY overrides /src/overrides
COPY tools/localize-docs-assets.py /src/tools/
RUN cd /src && VERSION="$VERSION" zensical build --strict -f mkdocs.embedded.yml \
    && python3 tools/localize-docs-assets.py site-embedded && mv site-embedded /site

FROM docker.io/library/ubuntu:24.04
ARG TARGETARCH

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl openssh-client tini iputils-ping iproute2 iptables wireguard-tools libnss-wrapper \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --system --uid 10001 --home-dir /data --shell /usr/sbin/nologin homegap \
    && install -d -o homegap -g homegap -m 0700 /data \
    && install -d -m 0755 /mesh /identity /sign-in /vpn

COPY --from=lego /usr/local/bin/lego /usr/local/bin/lego
COPY --from=map /src/map/world.pmtiles /usr/share/homegap/map/world.pmtiles
COPY --from=docs /site /usr/share/homegap/docs
# The files of the homelab stack, which `homegap init` and upgrade.sh write to the folder of the user.
COPY deploy/compose.yml deploy/upgrade.sh deploy/.env.example deploy/compose.override.example.yml /usr/share/homegap/deploy/
COPY config/config.example.yml /usr/share/homegap/deploy/config/config.example.yml
COPY config/config.starter.yml /usr/share/homegap/deploy/starter/config.yml
COPY build/bin/linuxX64/releaseExecutable/homegap.kexe /tmp/homegap-amd64
COPY build/bin/linuxArm64/releaseExecutable/homegap.kexe /tmp/homegap-arm64
RUN if [ "${TARGETARCH:-$(dpkg --print-architecture)}" = "amd64" ]; then mv /tmp/homegap-amd64 /usr/local/bin/homegap; else mv /tmp/homegap-arm64 /usr/local/bin/homegap; fi \
    && rm -f /tmp/homegap-* && chmod 0755 /usr/local/bin/homegap

# The commit of the build. The orchestrator gives it to the agent of each node, so a node pulls
# the image again when a tag such as `main` goes to a new build.
ARG REVISION=
ENV HOMEGAP_REVISION=$REVISION
ENV HOMEGAP_CONFIG=/config/config.yml
VOLUME ["/data"]
EXPOSE 8088
ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/bin/homegap"]
CMD ["run"]
