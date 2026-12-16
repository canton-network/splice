// Copyright © Splice contributors
import { setupWorker, SetupWorker } from 'msw/browser';

import { buildScanMock } from './handlers/scan-api';

const URL = 'http://localhost:5014';

export const worker: SetupWorker = setupWorker(...buildScanMock(URL));
