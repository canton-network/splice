#!/usr/bin/env bash
# Copyright © Splice contributors

set -eou pipefail

cd "$(dirname "${BASH_SOURCE[0]}")"

(cd "$SPLICE_ROOT"; sbt docs/bundle)

cd html/html
python -m http.server 8000 --bind 127.0.0.1
