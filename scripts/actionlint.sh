#!/usr/bin/env bash

# Copyright © Splice contributors

set -euo pipefail

# standardizes the flags we use for actionlint

actionlint -ignore '"secrets" section should not be empty'
