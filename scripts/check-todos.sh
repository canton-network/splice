#!/usr/bin/env bash

# Copyright © Splice contributors

set -e
# hub CLI used in checkTodos.sc requires GITHUB_USER and GITHUB_TOKEN
export GITHUB_TOKEN=$GH_TOKEN
export GITHUB_USER=$GH_USER

SPLICE_ROOT=$( git rev-parse --show-toplevel )

# Call the ammonite repl with the todo checker Scala script
(cd "$SPLICE_ROOT"; amm scripts/todo/src/checkTodos.sc)

echo ""
echo "See $SPLICE_ROOT/todo-out/ for the summary of the todo check."
