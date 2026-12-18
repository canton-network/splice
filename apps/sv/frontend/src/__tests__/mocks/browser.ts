// Copyright © Splice contributors
import { setupWorker, SetupWorker } from 'msw/browser';

import { buildSvMock } from './handlers/sv-api';

const URL = 'http://localhost:5014/api/sv';

export const worker: SetupWorker = setupWorker(...buildSvMock(URL));
