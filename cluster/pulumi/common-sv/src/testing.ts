// Copyright © Splice contributors
import { z } from 'zod';

const CatchupTestThresholdsSchema = z
  .object({
    sequencerMinEventsPerSecond: z.number().positive(),
    participantMinEventsPerSecond: z.number().positive(),
    mediatorMinEventsPerSecond: z.number().positive(),
    // delays under which a component is considered "caught up"
    sequencerBlockDelaySeconds: z.number().nonnegative(),
    participantDelaySeconds: z.number().nonnegative(),
    mediatorDelaySeconds: z.number().nonnegative(),
  })
  .strict();

export const CatchupTestSchema = z
  .object({
    thresholds: CatchupTestThresholdsSchema,
  })
  .strict();
