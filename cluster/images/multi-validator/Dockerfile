# Copyright © Splice contributors

ARG base_version

FROM splice-app:${base_version}

ARG base_version
LABEL org.opencontainers.image.base.name="splice-app:${base_version}"

COPY --chown=nonroot:nonroot app.conf pre-bootstrap.sh health-check.sh /app/
