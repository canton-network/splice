// Copyright © Splice contributors
import { setupWorker, SetupWorker } from 'msw/browser';

import { config } from '../setup/config';
import { buildWalletMock } from './handlers/wallet-api';

export const worker: SetupWorker = setupWorker(...buildWalletMock(config.services.validator.url));
