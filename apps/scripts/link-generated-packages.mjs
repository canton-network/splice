// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

// Links build-generated packages (Daml TS codegen and OpenAPI clients) into
// node_modules so that they resolve like installed packages without being
// declared in package.json.
//
// Reads generated-packages.json from the npm root given as the first argument,
// or from the current directory, which is the npm root when run as postinstall.

import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

const rootDir = path.resolve(process.argv[2] ?? process.cwd());
const nodeModules = path.join(rootDir, 'node_modules');
const config = JSON.parse(fs.readFileSync(path.join(rootDir, 'generated-packages.json'), 'utf8'));

function link(packageName, targetDir) {
  const linkPath = path.join(nodeModules, packageName);
  fs.mkdirSync(path.dirname(linkPath), { recursive: true });
  fs.rmSync(linkPath, { recursive: true, force: true });
  fs.symlinkSync(path.relative(path.dirname(linkPath), targetDir), linkPath, 'dir');
}

function readPackageName(dir) {
  return JSON.parse(fs.readFileSync(path.join(dir, 'package.json'), 'utf8')).name;
}

let linked = 0;
const skipped = [];
const missingAliases = [];

for (const damlJs of config.damlJs ? [config.damlJs] : []) {
  const damlJsDir = path.join(rootDir, damlJs.directory);
  if (!fs.existsSync(damlJsDir)) {
    skipped.push(damlJs.directory);
    continue;
  }
  for (const entry of fs.readdirSync(damlJsDir, { withFileTypes: true })) {
    if (!entry.isDirectory() || !fs.existsSync(path.join(damlJsDir, entry.name, 'package.json'))) continue;
    link(`@daml.js/${entry.name}`, path.join(damlJsDir, entry.name));
    linked++;
  }
  for (const [alias, dir] of Object.entries(damlJs.aliases ?? {})) {
    const target = path.join(damlJsDir, dir);
    if (!fs.existsSync(target)) {
      missingAliases.push(`@daml.js/${alias} -> ${dir}`);
      continue;
    }
    link(`@daml.js/${alias}`, target);
    linked++;
  }
}

// An entry is the client's directory, or { name, directory } to link it under another
// name than the one in its package.json.
for (const client of config.openApiClients ?? []) {
  const { directory: relDir, name } = typeof client === 'string' ? { directory: client } : client;
  const dir = path.resolve(rootDir, relDir);
  if (!fs.existsSync(path.join(dir, 'package.json'))) {
    skipped.push(relDir);
    continue;
  }
  const dist = path.join(dir, 'dist', 'index.js');
  const stale =
    !fs.existsSync(dist) || fs.statSync(dist).mtimeMs < fs.statSync(path.join(dir, 'package.json')).mtimeMs;
  if (stale) {
    execFileSync(path.join(nodeModules, '.bin', 'tsc'), ['-p', dir], { stdio: 'inherit' });
  }
  link(name ?? readPackageName(dir), dir);
  linked++;
}

console.log(`link-generated-packages: linked ${linked} packages`);
if (missingAliases.length > 0) {
  console.error(
    `link-generated-packages: generated-packages.json names versions that were not generated: ${missingAliases.join(', ')} (is the Daml version bump and the codegen in sync?)`
  );
  process.exit(1);
}
if (skipped.length > 0) {
  console.log(
    `link-generated-packages: not generated yet, skipped: ${skipped.join(', ')} (run the sbt codegen and npm install again)`
  );
}
