// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { expect, test } from 'vitest';
import App from '../../App';
import DesiredAmuletPrice from '../../components/amuletprice/DesiredAmuletPrice';
import { SvConfigProvider } from '../../utils';
import { Wrapper } from '../helpers';
import { svPartyId } from '../mocks/constants';
import { amuletPriceVotes } from '../mocks/amulet-price';
import { server, svUrl } from '../setup/setup';

test('login', async () => {
  const user = userEvent.setup();
  render(
    <SvConfigProvider>
      <App />
    </SvConfigProvider>
  );
  await user.type(await screen.findByRole('textbox'), 'sv1');
  await user.click(screen.getByRole('button', { name: 'Log In' }));
  expect(await screen.findAllByDisplayValue(svPartyId)).not.toHaveLength(0);
});

test('a desired price that is being typed survives a failed poll', async () => {
  let failing = false;
  server.use(
    http.get(`${svUrl}/v0/admin/sv/amulet-price/votes`, () =>
      failing ? HttpResponse.json({}, { status: 500 }) : HttpResponse.json(amuletPriceVotes)
    )
  );
  const user = userEvent.setup();
  render(
    <Wrapper>
      <DesiredAmuletPrice canEditVote />
    </Wrapper>
  );

  await screen.findByText('Your Desired Teluma Price');
  await user.click(document.getElementById('edit-amulet-price-button')!);
  const field = () => document.getElementById('desired-amulet-price-field') as HTMLInputElement;
  await user.clear(field());
  await user.type(field(), '0.02');

  failing = true;
  expect(await screen.findByText('Error, something went wrong.')).toBeInTheDocument();
  failing = false;

  await screen.findByText('Your Desired Teluma Price');
  expect(field()).toHaveValue('0.02');
});
