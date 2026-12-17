// Copyright © Splice contributors

/* eslint-disable @typescript-eslint/no-require-imports */
/* global require:readonly */

require('esbuild').build({
  entryPoints: ['./src/test/generate-load.ts'],
  sourcemap: true,
  bundle: true,
  target: 'es2020',
  platform: 'node',
  outfile: 'dist/generate-load.js',
  external: ['k6*', 'https://jslib.*'],
});
