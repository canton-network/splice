#! /bin/env bash

# Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

# Check if argument is provided
if [ "$#" -ne 1 ]; then
    echo "Usage: <version>"
    exit 1
fi

version=$1
crd_location="https://raw.githubusercontent.com/actions/actions-runner-controller/gha-runner-scale-set-${version}/charts/gha-runner-scale-set-controller/crds"

echo "Updating GHA runner scale set CRDs to $version"

kubectl apply --server-side --force-conflicts -f "${crd_location}/actions.github.com_autoscalinglisteners.yaml"
kubectl apply --server-side --force-conflicts -f "${crd_location}/actions.github.com_autoscalingrunnersets.yaml"
kubectl apply --server-side --force-conflicts -f "${crd_location}/actions.github.com_ephemeralrunners.yaml"
kubectl apply --server-side --force-conflicts -f "${crd_location}/actions.github.com_ephemeralrunnersets.yaml"
