// Copyright © Splice contributors
import { PulumiAbortController } from '../pulumi';
import { requestOperatorReconciliation } from '../pulumiOperations';
import { downSvRunbookStacks } from './pulumiDown';

const abortController = new PulumiAbortController();

async function resetSvRunbook(): Promise<void> {
  const stacks = await downSvRunbookStacks(abortController);
  // Make the operator (if used) redeploy the runbook, as it would otherwise only do so on a new commit
  await requestOperatorReconciliation(stacks);
}

resetSvRunbook().catch(e => {
  console.error('Failed to run reset');
  console.error(e);
  process.exit(1);
});
