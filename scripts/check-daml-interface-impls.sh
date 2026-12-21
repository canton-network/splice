#!/usr/bin/env bash

# Copyright © Splice contributors

set -euo pipefail

source "${TOOLS_LIB}/libcli.source"

if rg -P '(?<!Default)Impl (?!(:|this self arg))[^=]*$' -g '**/*-api-*/**/*.daml' -g '!**/.daml/**'
then
    _error "Interface choices should always pass 'this self arg' in that order"
fi

if rg -P '(?<!Default)ExtraObservers (?!(:|this arg))[^=]*$' -g '**/*-api-*/**/*.daml' -g '!**/.daml/**'
then
    _error "Extra choice observers on interfaces should always pass 'this arg' in that order"
fi
