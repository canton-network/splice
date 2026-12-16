// Copyright © Splice contributors
const defaultInterval = 1000; // in ms

export class PollingStrategy {
  /** disable polling outright */
  static NONE = false as const;

  /** poll with the default interval forever */
  static FIXED: number = defaultInterval;
}
