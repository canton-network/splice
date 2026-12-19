// Copyright © Splice contributors
import { awaitAllOrThrowAllExceptions, PulumiAbortController } from '../pulumi';
import { runAllValidatorsUp } from './pulumiUp';

const abortController = new PulumiAbortController();

awaitAllOrThrowAllExceptions(runAllValidatorsUp(abortController)).catch(err => {
  console.error('Failed to run up');
  console.error(err);
  process.exit(1);
});
