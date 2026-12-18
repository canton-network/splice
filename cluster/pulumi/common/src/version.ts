// Copyright © Splice contributors
import { activeVersion } from '@canton-network/splice-pulumi-common';

export function versionFromDefault(): string {
  if (activeVersion.type == 'remote') {
    return activeVersion.version;
  } else {
    throw new Error('No valid version found; "local" versions not supported');
  }
}
