// Copyright © Splice contributors
import { createProgram } from "./token-standard-cli";

try {
  createProgram().parse();
} catch (e) {
  console.error("Failed to run CLI", e);
  throw e;
}
