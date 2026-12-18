// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { defineConfig, loadEnv } from 'vite';

export default defineConfig(({ mode }) => ({
  optimizeDeps: {
    // The generated client is symlinked into node_modules and ships as CommonJS.
    include: ['@canton-network/scan-proxy-openapi'],
  },
  server: {
    proxy: {
      '/api/validator':
        loadEnv(mode, process.cwd(), 'VALIDATOR_PROXY_TARGET').VALIDATOR_PROXY_TARGET ??
        'http://127.0.0.1:5103',
    },
  },
  build: { outDir: 'build' },
}));
