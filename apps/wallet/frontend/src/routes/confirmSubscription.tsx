// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import {
  AmountDisplay,
  Loading,
  ErrorDisplay,
  IntervalDisplay,
  DisableConditionally,
  unitToCurrency,
} from '@canton-network/splice-common-frontend';
import { Contract } from '@canton-network/splice-common-frontend-utils';
import BigNumber from 'bignumber.js';
import { useParams, useSearchParams } from 'react-router';

import { Alert, Box, Button, Container, Stack, Typography } from '@mui/material';
import { useMutation } from '@tanstack/react-query';

import {
  SubscriptionRequest,
  SubscriptionRequest as damlSubscriptionRequest,
} from '@daml.js/splice-wallet-payments/lib/Splice/Wallet/Subscriptions';
import { ContractId } from '@daml/types';

import BftAnsEntry from '../components/BftAnsEntry';
import { useWalletClient } from '../contexts/WalletServiceContext';
import { useSubscriptionRequest } from '../hooks';
import useAmuletPrice from '../hooks/scan-proxy/useAmuletPrice';
import { convertCurrency } from '../utils/currencyConversion';

export const ConfirmSubscription: React.FC = () => {
  const { cid } = useParams();
  const subscriptionRequestQuery = useSubscriptionRequest(cid!);
  const isDataUndefined = subscriptionRequestQuery.data === undefined;

  if (subscriptionRequestQuery.isLoading) {
    return <Loading />;
  }

  return (
    <Container maxWidth="md">
      <Stack spacing={4} sx={{ alignItems: 'center', paddingTop: 4 }}>
        {subscriptionRequestQuery.isError || isDataUndefined ? (
          <Box sx={{ display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            <ErrorDisplay message={'Error while fetching subscription request and amulet price'} />
          </Box>
        ) : (
          <>
            <Stack spacing={1} sx={{ alignItems: 'center' }}>
              <Stack direction="row" spacing={1} sx={{ alignItems: 'center' }}>
                <Typography variant="h6">Confirm Subscription to </Typography>
                <BftAnsEntry
                  partyId={subscriptionRequestQuery.data.payload.subscriptionData.receiver}
                  variant="h5"
                />
              </Stack>
              <Stack direction="row" spacing={1} sx={{ alignItems: 'center' }}>
                <Typography variant="body2">via </Typography>
                <BftAnsEntry
                  partyId={subscriptionRequestQuery.data.payload.subscriptionData.provider}
                  variant="body2"
                />
              </Stack>
            </Stack>
            <SubscriptionContainer subscription={subscriptionRequestQuery.data} />
          </>
        )}
      </Stack>
    </Container>
  );
};

export default ConfirmSubscription;

const SubscriptionContainer: React.FC<{ subscription: Contract<SubscriptionRequest> }> = ({
  subscription,
}) => {
  const amuletPriceQuery = useAmuletPrice();

  if (amuletPriceQuery.isLoading) {
    return <Loading />;
  }

  if (amuletPriceQuery.isError || amuletPriceQuery.data === undefined) {
    return <ErrorDisplay message={'Error while fetching amulet price'} />;
  }

  const payData = subscription.payload.payData;
  const amount = new BigNumber(payData.paymentAmount.amount);
  const unit = payData.paymentAmount.unit;
  const converted = convertCurrency(amount, unit, amuletPriceQuery.data);

  return (
    <Container maxWidth="xl">
      <Box sx={{ bgcolor: 'colors.neutral.10', border: 1, borderColor: 'colors.neutral.15' }}>
        <Stack spacing={4} sx={{ alignItems: 'center', marginY: 4 }}>
          <Stack sx={{ alignItems: 'center' }}>
            <Typography variant="body1">Description</Typography>
            <Typography variant="h6" className="sub-request-description">
              {subscription.payload.subscriptionData.description}
            </Typography>
          </Stack>
          <Typography variant="body1">Subscription Details</Typography>
          <Stack sx={{ alignItems: 'center' }}>
            <Typography variant="h6" className="sub-request-price">
              <AmountDisplay amount={amount} currency={unit} /> per{' '}
              <IntervalDisplay microseconds={payData.paymentInterval.microseconds} />
            </Typography>
            <Typography variant="body2" className="sub-request-price-converted">
              <AmountDisplay amount={converted.amount} currency={converted.currency} /> @{' '}
              <AmountDisplay amount={amuletPriceQuery.data} currency={unit} />/
              {unitToCurrency(converted.currency)}
            </Typography>
            <Typography variant="body2">Fees will be added.</Typography>
          </Stack>
          <Stack sx={{ alignItems: 'center' }}>
            <Typography variant="body2">The first payment will be deducted immediately.</Typography>
          </Stack>
          <ConfirmSubscriptionButton cid={subscription.contractId} />
        </Stack>
      </Box>
    </Container>
  );
};

const ConfirmSubscriptionButton: React.FC<{ cid: ContractId<damlSubscriptionRequest> }> = ({
  cid,
}) => {
  const { acceptSubscriptionRequest } = useWalletClient();
  const [searchParams] = useSearchParams();
  const redirect = searchParams.get('redirect');

  const acceptMutation = useMutation({
    mutationFn: async () => {
      await acceptSubscriptionRequest(cid);
    },
    onSuccess: () => {
      if (redirect) {
        window.location.assign(redirect);
      }
    },
    onError: error => {
      console.error('Failed to accept subscription request', error);
    },
    // Accepting is not idempotent: a retry after an attempt that did go through would fail on the
    // archived request.
    retry: false,
  });

  return (
    <Stack spacing={2} sx={{ alignItems: 'center' }}>
      {acceptMutation.isError && (
        <Alert severity="error" className="sub-request-accept-error">
          Failed to accept subscription request:{' '}
          {acceptMutation.error instanceof Error
            ? acceptMutation.error.message
            : JSON.stringify(acceptMutation.error)}
        </Alert>
      )}
      <DisableConditionally
        conditions={[
          {
            disabled: acceptMutation.isPending || acceptMutation.isSuccess,
            reason: 'Loading...',
          },
        ]}
      >
        <Button
          variant="pill"
          size="large"
          onClick={() => acceptMutation.mutate()}
          className="sub-request-accept-button"
        >
          Confirm Subscription
        </Button>
      </DisableConditionally>
    </Stack>
  );
};
