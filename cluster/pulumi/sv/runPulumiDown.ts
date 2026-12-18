// Copyright © Splice contributors
import { PulumiAbortController } from '../pulumi';
import { downAllTheSvStacks } from './pulumiDown';

const abortController = new PulumiAbortController();

downAllTheSvStacks(abortController).catch(e => {
  console.error('Failed to run destroy');
  console.error(e);
  process.exit(1);
});
