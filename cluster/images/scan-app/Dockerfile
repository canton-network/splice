# Copyright © Splice contributors

ARG base_version

FROM splice-app:${base_version}

ARG base_version
LABEL org.opencontainers.image.base.name="splice-app:${base_version}"

EXPOSE 5012
EXPOSE 10013

COPY app.conf /app/

HEALTHCHECK --start-period=10m \
  CMD wget --no-verbose --tries=1 --spider http://localhost:5012/api/scan/readyz || exit 1
