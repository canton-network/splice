// Copyright © Splice contributors

import type { HTMLAttributes } from 'react';

export const dataTestId = (testId: string): HTMLAttributes<HTMLElement> =>
  ({
    'data-testid': testId,
  }) as HTMLAttributes<HTMLElement>;
