// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { awaitAllOrThrowAllExceptions, Operation, PulumiAbortController } from '../pulumi';
import { downStack } from '../pulumiOperations';
import { runDSyncProjectForAllNodes } from './pulumi';

export function startDownOperationsForDSyncStacks(
  abortController: PulumiAbortController
): Operation[] {
  return runDSyncProjectForAllNodes(
    'down',
    stack => {
      return downStack(stack, abortController);
    },
    false
  );
}

export async function downAllTheDSyncStacks(abortController: PulumiAbortController): Promise<void> {
  await awaitAllOrThrowAllExceptions(startDownOperationsForDSyncStacks(abortController));
}
