# Scalar managed base image:
# - https://github.com/orgs/scalar-labs/packages/container/package/jre21
# You can confirm the digest with:
#   docker buildx imagetools inspect ghcr.io/scalar-labs/jre21:<TAG>
FROM ghcr.io/scalar-labs/jre21:21.0.13.1_2.202612010455@sha256:c70a77453dc718e5fc22192ea6e6f0e4b0172e1b3d11ad0d4f00fc72eb96a422 AS builder

COPY scalardl-cleanup.tar docker-entrypoint.sh /tmp/build/
RUN mkdir -p /out \
 && tar -xf /tmp/build/scalardl-cleanup.tar -C /out --strip-components=1 \
 && cp /tmp/build/docker-entrypoint.sh /out/ \
 && chmod +x /out/docker-entrypoint.sh

# Scalar managed base image:
# - https://github.com/orgs/scalar-labs/packages/container/package/jre21
# You can confirm the digest with:
#   docker buildx imagetools inspect ghcr.io/scalar-labs/jre21:<TAG>
FROM ghcr.io/scalar-labs/jre21:21.0.13.1_2.202612010455@sha256:c70a77453dc718e5fc22192ea6e6f0e4b0172e1b3d11ad0d4f00fc72eb96a422

RUN groupadd -r --gid 201 scalar \
 && useradd -r --uid 201 -g scalar -s /usr/sbin/nologin scalar

WORKDIR /scalar

# Deliberately left owned by root:root (COPY's default — no --chown): uid 201 gets
# read/execute but cannot write, so a compromised JVM process cannot rewrite the
# entrypoint or the jars it is about to load.
COPY --from=builder /out /scalar/scalardl-cleanup

USER 201:201

ENV JAVA_OPT_MAX_RAM_PERCENTAGE='60.0'

ARG IMAGE_NAME
ARG IMAGE_VERSION
ARG IMAGE_RELEASE

LABEL name="${IMAGE_NAME}" \
      maintainer="Scalar, Inc." \
      vendor="Scalar, Inc." \
      version="${IMAGE_VERSION}" \
      release="${IMAGE_RELEASE}" \
      summary="ScalarDL Cleanup Tools Container Image" \
      description="Command-line tools that let ScalarDL operators safely reclaim space by removing stale records left behind by completed transactions from Ledger's coordinator table and the Auditor's request proof table."

WORKDIR /scalar/scalardl-cleanup

ENTRYPOINT ["./docker-entrypoint.sh"]

CMD ["--help"]
