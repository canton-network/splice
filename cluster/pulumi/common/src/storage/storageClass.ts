// Copyright © Splice contributors
import { spliceConfig } from '../config/config';

export const standardStorageClassName = 'hyperdisk-standard-rwo';

export function persistentHeapDumpsPvc(): { size: string; volumeStorageClass: string } | undefined {
  return spliceConfig.configuration.persistentHeapDumps
    ? { size: '35Gi', volumeStorageClass: standardStorageClassName }
    : undefined;
}

export const infraStandardStorageClassName = 'hyperdisk-standard-rwo';

export const infraPremiumStorageClassName = 'hyperdisk-balanced-rwo';
export const pvcSuffix = 'hd-pvc';
