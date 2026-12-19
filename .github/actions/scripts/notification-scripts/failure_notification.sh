#!/usr/bin/env bash
# Copyright © Splice contributors

set -eou pipefail

SCRIPT_DIR="$( cd -- "$( dirname -- "${BASH_SOURCE[0]}" )" &> /dev/null && pwd )"

"${SCRIPT_DIR}/../install-deps.sh"
"${SCRIPT_DIR}/failure_notification.py" "$@"
