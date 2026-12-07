// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { dsoInfo } from '@canton-network/splice-common-test-handlers';
import { describe, expect, onTestFinished, test } from 'vitest';
import { renderDappApp } from '../helpers';
import { otherSvPartyId } from '../mocks/amulet-price';
import { svPartyId } from '../mocks/constants';
import { server, svUrl } from '../setup/setup';

const recordSvAppCalls = (): string[] => {
  const svCalls: string[] = [];
  const listener = ({ request }: { request: Request }) => {
    if (request.url.startsWith(svUrl)) svCalls.push(request.url);
  };
  server.events.on('request:start', listener);
  onTestFinished(() => server.events.removeListener('request:start', listener));
  return svCalls;
};

const findAllByClassName = async (className: string): Promise<Element[]> => {
  await screen.findAllByText((_, element) => element?.classList.contains(className) ?? false);
  return Array.from(document.getElementsByClassName(className));
};

describe('Global Synchronizer Information page in dApp mode', () => {
  test('shows the DSO info from Scan without the node status', async () => {
    const svCalls = recordSvAppCalls();
    renderDappApp('/dso');

    expect(await screen.findByText('Active Super Validators')).toBeInTheDocument();
    expect(window.location.pathname).toBe('/dso');
    expect(screen.getByText('Decentralized Synchronizer Operations')).toBeInTheDocument();
    // Party ids are rendered in read-only inputs.
    expect(screen.getByDisplayValue(dsoInfo.dso_party_id)).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: 'DSO Info' })).toBeInTheDocument();
    expect(screen.getByRole('tab', { name: 'Teluma Info' })).toBeInTheDocument();

    // There is no viewer SV and no SV app to ask for the sequencer and mediator status.
    expect(screen.queryByText('Super Validator Information')).not.toBeInTheDocument();
    expect(screen.queryByRole('tab', { name: 'Domain Node Status' })).not.toBeInTheDocument();
    expect(svCalls).toEqual([]);
  });

  test('is reachable from the navigation', async () => {
    const user = userEvent.setup();
    renderDappApp('/');
    await user.click(await screen.findByTestId('navlink-dso'));
    expect(await screen.findByText('Active Super Validators')).toBeInTheDocument();
  });
});

describe('Amulet price page in dApp mode', () => {
  test('shows the prices and open mining rounds from Scan without the editor', async () => {
    const svCalls = recordSvAppCalls();
    renderDappApp('/amulet-price');

    expect(
      await screen.findByText('Desired Teluma Prices of Super Validators')
    ).toBeInTheDocument();
    expect(window.location.pathname).toBe('/amulet-price');

    // Median of the two desired prices (1.5 and 0.5).
    expect(document.getElementById('median-amulet-price-usd')).toHaveTextContent('1 USD');

    // Every SV's desired price is listed: there is no viewer SV to leave out.
    const priceRows = await findAllByClassName('amulet-price-table-row');
    expect(priceRows).toHaveLength(2);
    expect(screen.getByDisplayValue(svPartyId)).toBeInTheDocument();
    expect(screen.getByDisplayValue(otherSvPartyId)).toBeInTheDocument();

    const roundRows = await findAllByClassName('open-mining-round-row');
    expect(roundRows.map(row => row.querySelector('.round-number')?.textContent)).toEqual([
      '18',
      '17',
    ]);

    expect(screen.queryByText('Your Desired Teluma Price')).not.toBeInTheDocument();
    expect(document.getElementById('edit-amulet-price-button')).toBeNull();
    expect(svCalls).toEqual([]);
  });

  test('is reachable from the navigation', async () => {
    const user = userEvent.setup();
    renderDappApp('/');
    await user.click(await screen.findByTestId('navlink-amulet-price'));
    expect(await screen.findByText('Open Mining Rounds')).toBeInTheDocument();
  });
});
