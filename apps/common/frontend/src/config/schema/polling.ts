// Copyright © Splice contributors
import { z } from 'zod';

const pollIntervalSchema = z.preprocess(x => (x ? Number(x) : undefined), z.number().optional());

export { pollIntervalSchema };
