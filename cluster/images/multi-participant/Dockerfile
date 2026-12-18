# Copyright © Splice contributors

ARG base_version

FROM canton:${base_version}

ARG base_version
LABEL org.opencontainers.image.base.name="canton:${base_version}"

COPY --chown=nonroot:nonroot pre-bootstrap.sh app.conf /app/
