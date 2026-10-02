// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { JSX, useState } from 'react';

import { Button, ButtonProps, Typography } from '@mui/material';

import { AppPaymentRequest } from '@daml.js/splice-wallet-payments/lib/Splice/Wallet/Payment/module';
import { SubscriptionRequest } from '@daml.js/splice-wallet-payments/lib/Splice/Wallet/Subscriptions/module';
import { ContractId } from '@daml/types';

interface Props<T> extends ButtonProps {
  text: string;
  createPaymentRequest: () => Promise<ContractId<T>>;
  redirectPath?: string;
  walletPath: string;
}

const WalletButton = <T,>(props: Props<T>, walletPage: string) => {
  const { text, createPaymentRequest, walletPath, redirectPath, ...buttonProps } = props;
  const [clicked, setClicked] = useState(false);

  const onClick = () => {
    setClicked(true);
    createPaymentRequest()
      .then(cid => {
        const here = window.location.origin.toString();
        const redirectTo = encodeURIComponent(here + (redirectPath || ''));
        window.location.assign(`${walletPath}/${walletPage}/${cid}/?redirect=${redirectTo}`);
      })
      .catch(err => {
        console.error('Failed to create payment request', err);
        setClicked(false);
      });
  };

  return (
    <Button {...buttonProps} onClick={onClick} disabled={clicked}>
      <Typography variant="body1" sx={{ textTransform: 'none' }}>
        {text}
      </Typography>
    </Button>
  );
};

export const TransferButton: (props: Props<AppPaymentRequest>) => JSX.Element = (
  props: Props<AppPaymentRequest>
) => WalletButton(props, 'confirm-payment');

export const SubscriptionButton: (props: Props<SubscriptionRequest>) => JSX.Element = (
  props: Props<SubscriptionRequest>
) => WalletButton(props, 'confirm-subscription');
