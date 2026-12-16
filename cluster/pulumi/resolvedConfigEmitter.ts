// Copyright © Splice contributors
import {
  loadClusterYamlConfig,
  getClusterConfigPath,
} from '@canton-network/splice-pulumi-common/src/config/configLoader';
import { writeFileSync } from 'fs';
import { dump } from 'js-yaml';
import { dirname, resolve } from 'path';

const config = loadClusterYamlConfig();
const header = '# This file is generated automatically. Do not edit directly.\n';
const resolvedConfigYaml = dump(config, {
  sortKeys: true,
  lineWidth: -1,
  noRefs: true,
  forceQuotes: true,
});
const resolvedConfigPath = resolve(dirname(getClusterConfigPath()), 'config.resolved.yaml');
writeFileSync(resolvedConfigPath, `${header}${resolvedConfigYaml}`);
