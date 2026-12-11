// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { fireEvent, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, onTestFinished, test } from 'vitest';
import { PROPOSAL_REVIEW_TITLE } from '../../utils/constants';
import { renderDappApp } from '../helpers';
import { server, svUrl } from '../setup/setup';

const recordSvAppCalls = () => {
  const svCalls: string[] = [];
  const listener = ({ request }: { request: Request }) => {
    if (request.url.startsWith(svUrl)) svCalls.push(request.url);
  };
  server.events.on('request:start', listener);
  onTestFinished(() => server.events.removeListener('request:start', listener));
  return svCalls;
};

describe('Create proposal in dApp mode', () => {
  test('the governance page links to the create forms', async () => {
    const user = userEvent.setup();
    renderDappApp('/');
    await screen.findByTestId('governance-page-header-title');
    await user.click(screen.getByText('Initiate Proposal'));
    expect(await screen.findByTestId('initiate-proposal-layout')).toBeInTheDocument();
    expect(window.location.pathname).toBe('/governance/proposals/create');
  });

  test('a form can be filled in and reviewed, but not submitted', async () => {
    const svCalls = recordSvAppCalls();
    const user = userEvent.setup();
    renderDappApp('/governance/proposals/create?action=SRARC_OffboardSv');

    expect(await screen.findByTestId('proposal-submission-unavailable-info')).toBeInTheDocument();
    await user.type(screen.getByTestId('offboard-sv-summary'), 'Summary of the proposal');
    await user.type(screen.getByTestId('offboard-sv-url'), 'https://example.com');
    fireEvent.mouseDown(screen.getByRole('combobox'));
    await user.click(await screen.findByText('Digital-Asset-Eng-2'));
    await user.click(screen.getByTestId('offboard-sv-action'));

    const reviewButton = screen.getByTestId('submit-button');
    expect(reviewButton).toHaveTextContent('Review Proposal');
    await waitFor(() => expect(reviewButton).toBeEnabled());
    await user.click(reviewButton);

    expect(await screen.findByText(PROPOSAL_REVIEW_TITLE)).toBeInTheDocument();
    const submitButton = screen.getByTestId('submit-button');
    expect(submitButton).toHaveTextContent('Submit Proposal');
    expect(submitButton).toBeDisabled();
    expect(screen.getByTestId('proposal-submission-unavailable-info')).toBeInTheDocument();
    expect(svCalls).toEqual([]);
  });

  test('the DSO rules configuration form is read-only', async () => {
    renderDappApp('/governance/proposals/create?action=SRARC_SetConfig');

    expect(await screen.findByTestId('dso-config-read-only-info')).toBeInTheDocument();
    expect(await screen.findByTestId('config-field-voteCooldownTime')).toBeDisabled();
    expect(screen.getByTestId('submit-button')).toBeDisabled();
  });

  test('the Amulet rules configuration form is editable', async () => {
    renderDappApp('/governance/proposals/create?action=CRARC_SetConfig');

    expect(await screen.findByTestId('config-field-transferPreapprovalFee')).toBeEnabled();
    expect(screen.queryByTestId('dso-config-read-only-info')).not.toBeInTheDocument();
  });
});
