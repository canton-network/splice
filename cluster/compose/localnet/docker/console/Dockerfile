# Copyright © Splice contributors

ARG BASE_IMAGE

FROM sgaunet/jwt-cli:latest AS jwtcli

FROM $BASE_IMAGE
COPY --from=jwtcli /jwt-cli /usr/bin/jwt-cli

WORKDIR /app
ENTRYPOINT ["/usr/bin/tini", "--", "/app/entrypoint.sh"]
