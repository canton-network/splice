// Copyright © Splice contributors
import { setupServer, SetupServer } from 'msw/node';
import { corsPreflightHandler } from '@canton-network/splice-common-test-handlers';

import { Services } from '../setup/setup';
import { buildScanMock } from './handlers/scan-api';

export const buildServer = ({ scan }: Services): SetupServer =>
  setupServer(corsPreflightHandler, ...buildScanMock(scan.url));
