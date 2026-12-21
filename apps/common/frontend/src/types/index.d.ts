// Copyright © Splice contributors
import { Config } from '../config';

export {};

declare global {
  interface Window {
    splice_config: Config;
  }
  type Conversion = 'CCtoUSD' | 'USDtoCC';
}
