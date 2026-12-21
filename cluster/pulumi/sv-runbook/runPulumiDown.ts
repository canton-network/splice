// Copyright © Splice contributors
import { PulumiAbortController } from '../pulumi';
import { downSvRunbookStacks } from './pulumiDown';

const abortController = new PulumiAbortController();

downSvRunbookStacks(abortController).catch(e => {
  console.error('Failed to run down');
  console.error(e);
  process.exit(1);
});
