// Copyright © Splice contributors
export type SweepConfig = {
  fromParty: string;
  toParty: string;
  maxBalance: number;
  minBalance: number;
  useTransferPreapproval?: boolean;
  useTokenStandardTransfer?: boolean;
};
