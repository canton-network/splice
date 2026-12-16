// Copyright © Splice contributors
import { PulumiAbortController } from '../pulumi';
import { downAllTheValidatorsStacks } from './pulumiDown';

const abortController = new PulumiAbortController();

downAllTheValidatorsStacks(abortController).catch(e => {
  console.error('Failed to run destroy');
  console.error(e);
  process.exit(1);
});
