// Copyright © Splice contributors
export {};

declare global {
  interface Window {
    splice_config: import('src/utils/config.tsx').Config;
  }
}
