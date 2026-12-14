// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { render, screen, within } from '@testing-library/react';
import { afterEach, describe, expect, test, vi } from 'vitest';
import { SetAmuletConfigRulesForm } from '../../components/forms/SetAmuletConfigRulesForm';
import { SetDsoConfigRulesForm } from '../../components/forms/SetDsoConfigRulesForm';
import { Wrapper } from '../helpers';
import { scanUrl } from '../setup/setup';

// The forms are rendered on their own with the operator providers and only the mode switch set to
// dApp mode; dapp-create-proposal.test.tsx covers them inside the dApp-mode app.
const dappMode = vi.hoisted(() => ({ enabled: false }));
vi.mock('../../utils', async importOriginal => ({
  ...(await importOriginal<typeof import('../../utils')>()),
  useDappModeConfig: () => (dappMode.enabled ? { enabled: true, scanUrl } : undefined),
}));
const enableDappMode = () => {
  dappMode.enabled = true;
};
afterEach(() => {
  dappMode.enabled = false;
});

describe('Set DSO Config Rules Form', () => {
  test('is read-only in dApp mode', async () => {
    enableDappMode();
    render(
      <Wrapper>
        <SetDsoConfigRulesForm />
      </Wrapper>
    );

    expect(await screen.findByTestId('config-field-voteCooldownTime')).toBeDisabled();
    const inputs = screen
      .getAllByTestId(/^config-field-/)
      .filter(element => element instanceof HTMLInputElement);
    expect(inputs.length).toBeGreaterThan(10);
    inputs.forEach(input => expect(input).toBeDisabled());
    expect(screen.getByTestId('switchover-add')).toBeDisabled();
    expect(
      within(screen.getByTestId('switchover-allow-non-future')).getByRole('checkbox')
    ).toBeDisabled();
    expect(screen.getByTestId('dso-config-read-only-info')).toBeInTheDocument();
    expect(screen.getByTestId('submit-button')).toBeDisabled();
  });

  test('stays editable in operator mode', async () => {
    render(
      <Wrapper>
        <SetDsoConfigRulesForm />
      </Wrapper>
    );

    expect(await screen.findByTestId('config-field-voteCooldownTime')).toBeEnabled();
    expect(screen.getByTestId('switchover-add')).toBeEnabled();
    expect(screen.queryByTestId('dso-config-read-only-info')).not.toBeInTheDocument();
  });
});

describe('Set Amulet Config Rules Form', () => {
  test('stays editable in dApp mode', async () => {
    enableDappMode();
    render(
      <Wrapper>
        <SetAmuletConfigRulesForm />
      </Wrapper>
    );

    expect(await screen.findByTestId('config-field-transferPreapprovalFee')).toBeEnabled();
    expect(screen.getByTestId('config-field-rewardConfigBatchSize')).toBeEnabled();
  });
});
