// Copyright © Splice contributors
import BigNumber from 'bignumber.js';

export const parseBigNumber = (text: string): BigNumber => {
  try {
    return new BigNumber(text);
  } catch {
    return new BigNumber(NaN);
  }
};
