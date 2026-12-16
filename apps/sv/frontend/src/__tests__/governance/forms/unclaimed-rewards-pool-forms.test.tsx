// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { beforeEach, describe, expect, test, vi } from 'vitest';
import { CreateUnallocatedUnclaimedActivityRecordForm } from '../../../components/forms/CreateUnallocatedUnclaimedActivityRecordForm';
import { CreateUnclaimedRewardsBurnForm } from '../../../components/forms/CreateUnclaimedRewardsBurnForm';
import { Wrapper } from '../../helpers';

const mockGetAvailableUnclaimedRewardsAmount = vi.fn();
let mockSvAdminClient:
  { getAvailableUnclaimedRewardsAmount: typeof mockGetAvailableUnclaimedRewardsAmount } | undefined;
vi.mock('../../../contexts/SvAdminServiceContext', async importOriginal => ({
  ...(await importOriginal<typeof import('../../../contexts/SvAdminServiceContext')>()),
  useOptionalSvAdminClient: () => mockSvAdminClient,
}));

const pool = '250';
const aboveThePool = '255';

const forms = [
  {
    name: 'Burn Unclaimed Rewards',
    Form: CreateUnclaimedRewardsBurnForm,
    prefix: 'create-unclaimed-rewards-burn',
    hasBeneficiary: false,
  },
  {
    name: 'Create Unclaimed Activity Record',
    Form: CreateUnallocatedUnclaimedActivityRecordForm,
    prefix: 'create-unallocated-unclaimed-activity-record',
    hasBeneficiary: true,
  },
];

const warning = () => screen.queryByTestId('unclaimed-rewards-pool-warning');

beforeEach(() => {
  vi.clearAllMocks();
  mockSvAdminClient = {
    getAvailableUnclaimedRewardsAmount: mockGetAvailableUnclaimedRewardsAmount,
  };
  mockGetAvailableUnclaimedRewardsAmount.mockResolvedValue({ amount: pool });
});

describe.each(forms)('$name pool warning', ({ Form, prefix, hasBeneficiary }) => {
  const renderForm = () => {
    const user = userEvent.setup();
    render(
      <Wrapper>
        <QueryClientProvider client={new QueryClient()}>
          <Form />
        </QueryClientProvider>
      </Wrapper>
    );
    return { user, amountInput: screen.getByTestId(`${prefix}-amount`) };
  };

  const enterAmount = async (
    user: ReturnType<typeof userEvent.setup>,
    amountInput: HTMLElement,
    amount: string
  ) => {
    await user.clear(amountInput);
    await user.type(amountInput, amount);
    await waitFor(() => expect(amountInput).toHaveValue(amount));
  };

  test('shows the pool amount', async () => {
    renderForm();

    expect(await screen.findByTestId('unclaimed-rewards-pool')).toHaveTextContent(
      'Unclaimed rewards pool: 250'
    );
    expect(warning()).not.toBeInTheDocument();
  });

  test('warns only while the amount exceeds the pool', async () => {
    const { user, amountInput } = renderForm();
    await screen.findByTestId('unclaimed-rewards-pool');

    for (const amount of ['249', pool, 'abc']) {
      await enterAmount(user, amountInput, amount);
      expect(warning()).not.toBeInTheDocument();
    }

    await enterAmount(user, amountInput, aboveThePool);
    expect(await screen.findByTestId('unclaimed-rewards-pool-warning')).toHaveTextContent(
      'The entered amount exceeds the unclaimed rewards pool.'
    );

    await enterAmount(user, amountInput, pool);
    await waitFor(() => expect(warning()).not.toBeInTheDocument());
  });

  test('keeps the warning on the review step without blocking it', async () => {
    const { user, amountInput } = renderForm();
    await screen.findByTestId('unclaimed-rewards-pool');

    await enterAmount(user, amountInput, aboveThePool);
    await user.type(screen.getByTestId(`${prefix}-summary`), 'Summary of the proposal');
    await user.type(screen.getByTestId(`${prefix}-url`), 'https://example.com');
    if (hasBeneficiary) {
      await user.type(screen.getByTestId(`${prefix}-beneficiary`), 'beneficiary123');
    }
    await user.click(screen.getByTestId(`${prefix}-action`));

    const reviewButton = screen.getByTestId('submit-button');
    await waitFor(() => expect(reviewButton).toBeEnabled());
    await user.click(reviewButton);
    expect(await screen.findByTestId('proposal-review')).toBeInTheDocument();
    expect(warning()).toBeInTheDocument();
  });

  test('stays usable without the pool when the request fails', async () => {
    mockGetAvailableUnclaimedRewardsAmount.mockRejectedValue(new Error('pool unavailable'));
    const { user, amountInput } = renderForm();

    await waitFor(() => expect(mockGetAvailableUnclaimedRewardsAmount).toHaveBeenCalled());
    await enterAmount(user, amountInput, aboveThePool);
    expect(screen.queryByTestId('unclaimed-rewards-pool')).not.toBeInTheDocument();
    expect(warning()).not.toBeInTheDocument();
  });

  test('neither queries nor shows the pool without an SV admin client', async () => {
    mockSvAdminClient = undefined;
    const { user, amountInput } = renderForm();

    await enterAmount(user, amountInput, aboveThePool);
    expect(screen.queryByTestId('unclaimed-rewards-pool')).not.toBeInTheDocument();
    expect(warning()).not.toBeInTheDocument();
    expect(mockGetAvailableUnclaimedRewardsAmount).not.toHaveBeenCalled();
  });
});
