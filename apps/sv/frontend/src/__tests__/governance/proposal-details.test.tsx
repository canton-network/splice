// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0
import { useUserState } from '@canton-network/splice-common-frontend';
import {
  focusManager,
  onlineManager,
  QueryClient,
  QueryClientProvider,
} from '@tanstack/react-query';
import { act, render, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { http, HttpResponse } from 'msw';
import { Route, Routes } from 'react-router';
import { afterEach, describe, expect, test, vi } from 'vitest';

import { VoteRequestDetails } from '../../routes/voteRequestDetails';
import { renderDappApp, Wrapper } from '../helpers';
import { svPartyId, voteRequests } from '../mocks/constants';
import { config } from '../setup/config';
import { scanUrl, server, svUrl } from '../setup/setup';

// The SV app's per-client-IP rate limiter answers a burst of requests with a 429 and this body.
const tooManyRequests = () =>
  HttpResponse.json(
    { error: 'Too Many Requests: Server is busy, please try again later.' },
    { status: 429 }
  );

const contractId = voteRequests.dso_rules_vote_requests[0].contract_id;

// Retries back off exponentially starting at one second, so give the page a few seconds.
const RETRY_TIMEOUT = { timeout: 5000 };

const AuthenticatedDetailsPage = () => {
  const { isAuthenticated } = useUserState();
  return isAuthenticated ? <VoteRequestDetails /> : null;
};

const renderDetailsPage = () => {
  window.sessionStorage.setItem('canton.network.wallet.userid', 'sv1');
  const user = userEvent.setup();
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  render(
    <Wrapper initialEntries={[`/governance/proposals/${contractId}`]}>
      <QueryClientProvider client={queryClient}>
        <Routes>
          <Route path="/governance/proposals/:contractId" element={<AuthenticatedDetailsPage />} />
        </Routes>
      </QueryClientProvider>
    </Wrapper>
  );
  return user;
};

const pollingConfig = config as typeof config & { pollInterval?: number };

afterEach(() => {
  window.sessionStorage.removeItem('canton.network.wallet.userid');
  delete pollingConfig.pollInterval;
});

describe('proposal details under rate limiting', () => {
  test('renders the proposal when nothing is rate limited', async () => {
    renderDetailsPage();

    expect(
      await screen.findByTestId('proposal-details-title', {}, RETRY_TIMEOUT)
    ).toHaveTextContent('Proposal Details');
  });

  test('renders the proposal after the lookup was rate limited once', async () => {
    server.use(http.get(`${svUrl}/v0/admin/sv/voterequests/:id`, tooManyRequests, { once: true }));

    renderDetailsPage();

    expect(
      await screen.findByTestId('proposal-details-title', {}, RETRY_TIMEOUT)
    ).toHaveTextContent('Proposal Details');
    expect(screen.queryByText(/Unable to find the proposal/)).not.toBeInTheDocument();
  });

  test('shows the success message after casting the vote was rate limited once', async () => {
    server.use(http.post(`${svUrl}/v0/admin/sv/votes`, tooManyRequests, { once: true }));

    const user = renderDetailsPage();
    const votingForm = await screen.findByTestId('your-vote-form', {}, RETRY_TIMEOUT);

    // Clicking Accept both selects the vote and submits; not awaited so the submitting state is observable.
    void user.click(within(votingForm).getByTestId('your-vote-accept'));

    const successMessage = await screen.findByTestId('vote-submission-success', {}, RETRY_TIMEOUT);
    expect(successMessage.textContent).toMatch(/Vote submitted successfully/);
  });
});

const lookupUrl = `${svUrl}/v0/admin/sv/voterequests/${contractId}`;
const votesUrl = `${svUrl}/v0/admin/sv/votes`;
const resultsUrl = `${svUrl}/v0/admin/sv/voteresults`;
const pollInterval = 200;

const fixture = voteRequests.dso_rules_vote_requests[0];
const openRequest = {
  ...fixture,
  payload: {
    ...(fixture.payload as object),
    action: {
      tag: 'ARC_DsoRules',
      value: { dsoAction: { tag: 'SRARC_OffboardSv', value: { sv: svPartyId } } },
    },
    votes: [],
  },
};
const recordedVote = {
  ...openRequest,
  payload: {
    ...openRequest.payload,
    votes: [[svPartyId, { sv: svPartyId, accept: true, reason: { body: 'Agreed', url: '' } }]],
  },
};

const closedResult = {
  request: { ...recordedVote.payload, trackingCid: contractId },
  completedAt: '2026-09-11T10:30:00Z',
  offboardedVoters: [],
  abstainingSvs: [],
  outcome: { tag: 'VRO_Rejected', value: { effectiveAt: '2026-09-11T10:30:00Z' } },
};

const unavailable = () => HttpResponse.json({ error: 'Temporarily unavailable' }, { status: 503 });
const notFound = () => HttpResponse.json({ error: 'Vote request not found' }, { status: 404 });
const findStatus = (status: string) =>
  screen.findByText(status, { selector: '[data-testid="proposal-details-status-value"]' });

const setPollInterval = (interval: number) => {
  pollingConfig.pollInterval = interval;
};

const voteResponse = (request: typeof fixture = openRequest) =>
  HttpResponse.json({ dso_rules_vote_request: request });

const yourVoteRow = () => {
  const row = screen
    .getAllByTestId('proposal-details-vote')
    .find(vote => within(vote).queryByTestId('proposal-details-voter-party-id-badge'));
  if (!row) throw new Error('Current SV vote row was not rendered');
  return within(row);
};

describe('proposal details refresh', () => {
  test('refreshes the proposal immediately after a successful submission', async () => {
    setPollInterval(60_000);
    let submitted = false;
    server.use(
      http.get(lookupUrl, () => voteResponse(submitted ? recordedVote : openRequest)),
      http.post(votesUrl, () => {
        submitted = true;
        return new HttpResponse(null, { status: 201 });
      })
    );

    const user = renderDetailsPage();
    await user.click(await screen.findByTestId('your-vote-accept'));

    expect(await screen.findByRole('tab', { name: 'Accepted (1)' })).toBeInTheDocument();
    expect(screen.getByTestId('your-vote-edit-button')).toBeInTheDocument();
  });

  test('shows the vote row, counts and Edit control once a poll sees the recorded vote', async () => {
    setPollInterval(pollInterval);
    let submitted = false;
    let ingested = false;
    let staleReadsAfterSubmission = 0;
    server.use(
      http.get(lookupUrl, () => {
        if (submitted && !ingested) staleReadsAfterSubmission++;
        return voteResponse(ingested ? recordedVote : openRequest);
      }),
      http.post(votesUrl, () => {
        submitted = true;
        return new HttpResponse(null, { status: 201 });
      })
    );

    const user = renderDetailsPage();
    await user.click(await screen.findByTestId('your-vote-accept'));

    expect(await screen.findByTestId('vote-submission-success')).toBeInTheDocument();
    await waitFor(() => expect(staleReadsAfterSubmission).toBeGreaterThan(0));
    expect(yourVoteRow().getByTestId('proposal-details-vote-status-value')).toHaveTextContent(
      'Awaiting Response'
    );
    expect(screen.getByRole('tab', { name: 'Accepted (0)' })).toBeInTheDocument();
    expect(screen.queryByTestId('your-vote-edit-button')).not.toBeInTheDocument();

    ingested = true;

    const edit = await screen.findByTestId('your-vote-edit-button');
    expect(yourVoteRow().getByTestId('proposal-details-vote-status-value')).toHaveTextContent(
      'Accepted'
    );
    expect(screen.getByRole('tab', { name: 'Accepted (1)' })).toBeInTheDocument();
    await user.click(edit);
    expect(screen.getByTestId('your-vote-reason-input')).toHaveValue('Agreed');
  });

  test('keeps the vote unrecorded when the submission fails', async () => {
    setPollInterval(60_000);
    const lookup = vi.fn(() => voteResponse());
    server.use(
      http.get(lookupUrl, lookup),
      http.post(votesUrl, () => HttpResponse.json({ error: 'Vote failed' }, { status: 500 }))
    );

    const user = renderDetailsPage();
    await user.click(await screen.findByTestId('your-vote-accept'));

    expect(await screen.findByTestId('vote-submission-error')).toBeInTheDocument();
    expect(screen.queryByTestId('vote-submission-success')).not.toBeInTheDocument();
    expect(yourVoteRow().getByTestId('proposal-details-vote-status-value')).toHaveTextContent(
      'Awaiting Response'
    );
    expect(screen.getByRole('tab', { name: 'Accepted (0)' })).toBeInTheDocument();
    expect(screen.queryByTestId('your-vote-edit-button')).not.toBeInTheDocument();
    expect(lookup).toHaveBeenCalledTimes(1);
  });

  test('keeps a closed proposal closed after focus and reconnect', async () => {
    setPollInterval(pollInterval);
    let lookupResponse = () => voteResponse(recordedVote);
    const lookup = vi.fn(() => lookupResponse());
    server.use(
      http.get(lookupUrl, lookup),
      http.post(resultsUrl, async ({ request }) => {
        const { accepted } = (await request.json()) as { accepted: boolean };
        return HttpResponse.json({ dso_rules_vote_results: accepted ? [] : [closedResult] });
      })
    );

    renderDetailsPage();
    expect(await screen.findByTestId('your-vote-edit-button')).toBeInTheDocument();
    lookupResponse = notFound;

    await findStatus('Rejected');
    lookupResponse = unavailable;
    const lookupsWhenClosed = lookup.mock.calls.length;

    act(() => {
      focusManager.setFocused(false);
      onlineManager.setOnline(false);
      focusManager.setFocused(true);
      onlineManager.setOnline(true);
      focusManager.setFocused(undefined);
    });

    await new Promise(resolve => setTimeout(resolve, pollInterval * 3));
    expect(lookup).toHaveBeenCalledTimes(lookupsWhenClosed);
    expect(screen.getByTestId('proposal-details-status-value')).toHaveTextContent('Rejected');
    expect(screen.queryByTestId('your-vote-edit-button')).not.toBeInTheDocument();
    expect(screen.queryByTestId('your-vote-form')).not.toBeInTheDocument();
  });

  test('preserves draft form input when the open proposal refreshes', async () => {
    setPollInterval(pollInterval);
    let summary = 'Original summary';
    server.use(
      http.get(lookupUrl, () =>
        voteResponse({
          ...openRequest,
          payload: { ...openRequest.payload, reason: { body: summary, url: '' } },
        })
      )
    );

    const user = renderDetailsPage();
    await user.type(await screen.findByTestId('your-vote-reason-input'), 'Draft explanation');
    await user.type(screen.getByTestId('your-vote-url-input'), 'https://example.com/draft');
    summary = 'Refreshed summary';

    await screen.findByText('Refreshed summary');
    expect(screen.getByTestId('your-vote-reason-input')).toHaveValue('Draft explanation');
    expect(screen.getByTestId('your-vote-url-input')).toHaveValue('https://example.com/draft');
  });

  test('keeps an open proposal visible after a non-404 refresh failure and recovers on a later poll', async () => {
    setPollInterval(pollInterval);
    let lookupFails = false;
    let failures = 0;
    let request: typeof fixture = openRequest;
    const fetchHistory = vi.fn(() => HttpResponse.json({ dso_rules_vote_results: [] }));
    server.use(
      http.get(lookupUrl, () => {
        if (lookupFails) {
          failures++;
          return HttpResponse.json({ error: 'Temporarily unavailable' }, { status: 503 });
        }
        return voteResponse(request);
      }),
      http.post(resultsUrl, fetchHistory)
    );

    renderDetailsPage();
    expect(await screen.findByTestId('your-vote-form')).toBeInTheDocument();
    lookupFails = true;

    await waitFor(() => expect(failures).toBeGreaterThanOrEqual(2));
    expect(screen.getByTestId('proposal-details-status-value')).toHaveTextContent('In Progress');
    expect(screen.getByTestId('your-vote-form')).toBeInTheDocument();
    expect(fetchHistory).not.toHaveBeenCalled();

    request = recordedVote;
    lookupFails = false;
    expect(await screen.findByRole('tab', { name: 'Accepted (1)' })).toBeInTheDocument();
  });
});

describe('proposal details recovery', () => {
  test('retries a transient first lookup and renders the open proposal', async () => {
    setPollInterval(60_000);
    const lookup = vi
      .fn()
      .mockImplementationOnce(unavailable)
      .mockImplementation(() => voteResponse());
    server.use(http.get(lookupUrl, lookup));

    renderDetailsPage();

    expect(
      await screen.findByTestId('proposal-details-status-value', {}, RETRY_TIMEOUT)
    ).toHaveTextContent('In Progress');
    expect(lookup).toHaveBeenCalledTimes(2);
  });

  test('offers a manual retry when initial lookup retries are exhausted', async () => {
    setPollInterval(60_000);
    let lookupResponse = unavailable;
    const lookup = vi.fn(() => lookupResponse());
    server.use(http.get(lookupUrl, lookup));

    const user = renderDetailsPage();
    const retry = await screen.findByRole('button', { name: 'Retry' }, { timeout: 12_000 });
    expect(screen.getByText('Unable to load the proposal. Try again.')).toBeInTheDocument();
    expect(lookup).toHaveBeenCalledTimes(4);
    lookupResponse = () => voteResponse();

    await user.click(retry);

    expect(await findStatus('In Progress')).toBeInTheDocument();
  }, 15_000);

  const scanLookupUrl = `${scanUrl}/v1/vote-requests/${contractId}`;
  const scanHistoryUrl = `${scanUrl}/v1/vote-results`;
  const scanRequest = () => HttpResponse.json({ vote_request: openRequest });

  test('rechecks Scan when the first open lookup is missing and history is empty', async () => {
    setPollInterval(pollInterval);
    let openIsVisible = false;
    const lookup = vi.fn(() => (openIsVisible ? scanRequest() : notFound()));
    const history = vi.fn(() => HttpResponse.json({ vote_results: [] }));
    server.use(http.get(scanLookupUrl, lookup), http.post(scanHistoryUrl, history));

    renderDappApp(`/governance/proposals/${contractId}`);
    await waitFor(() => expect(history).toHaveBeenCalledTimes(2));
    openIsVisible = true;

    expect(await findStatus('In Progress')).toBeInTheDocument();
    expect(lookup.mock.calls.length).toBeGreaterThan(1);
  });

  test('restarts Scan history at the first page after errors and empty searches', async () => {
    setPollInterval(pollInterval);
    let closed = false;
    const lookup = vi.fn(() => {
      if (!closed) return scanRequest();
      return rejectedPages.length === 0 ? notFound() : unavailable();
    });
    const rejectedPages: (string | undefined)[] = [];
    server.use(
      http.get(scanLookupUrl, lookup),
      http.post(scanHistoryUrl, async ({ request }) => {
        const { filters, page_token } = (await request.json()) as {
          filters: { accepted: boolean };
          page_token?: string;
        };
        if (filters.accepted) return HttpResponse.json({ vote_results: [] });
        rejectedPages.push(page_token);
        if (rejectedPages.length === 1) return unavailable();
        if (rejectedPages.length === 2) {
          return HttpResponse.json({ vote_results: [], next_page_token: 'next' });
        }
        if (page_token) return HttpResponse.json({ vote_results: [] });
        return HttpResponse.json({
          vote_results: [
            {
              record_time: closedResult.completedAt,
              synchronizer_id: 'global-domain::1220mock',
              update_id: 'update-1',
              event_number: 0,
              dso_rules_contract_id: 'dso-rules-cid',
              vote_result: closedResult,
            },
          ],
        });
      })
    );

    renderDappApp(`/governance/proposals/${contractId}`);
    await findStatus('In Progress');
    closed = true;
    await waitFor(() => expect(rejectedPages.length).toBeGreaterThan(0));
    const lookupsAtClosure = lookup.mock.calls.length;

    expect(await findStatus('Rejected')).toBeInTheDocument();
    expect(rejectedPages).toEqual([undefined, undefined, 'next', undefined]);
    expect(lookup).toHaveBeenCalledTimes(lookupsAtClosure);
  });

  test('stops after the history budget and retries history explicitly without reopening', async () => {
    setPollInterval(pollInterval);
    let lookupResponse = () => voteResponse();
    let historyIsReady = false;
    const lookup = vi.fn(() => lookupResponse());
    const history = vi.fn(async ({ request }) => {
      const { accepted } = (await request.json()) as { accepted: boolean };
      return historyIsReady
        ? HttpResponse.json({ dso_rules_vote_results: accepted ? [] : [closedResult] })
        : unavailable();
    });
    server.use(http.get(lookupUrl, lookup), http.post(resultsUrl, history));

    const user = renderDetailsPage();
    await findStatus('In Progress');
    lookupResponse = notFound;

    const retry = await screen.findByRole('button', { name: 'Retry' }, { timeout: 3000 });
    expect(
      screen.getByText('This proposal is closed. Its result could not be loaded.')
    ).toBeInTheDocument();
    expect(history).toHaveBeenCalledTimes(10);
    const lookupsAtClosure = lookup.mock.calls.length;
    lookupResponse = () => voteResponse();
    await new Promise(resolve => setTimeout(resolve, pollInterval * 2));
    expect(history).toHaveBeenCalledTimes(10);
    expect(lookup).toHaveBeenCalledTimes(lookupsAtClosure);
    expect(screen.queryByTestId('your-vote-form')).not.toBeInTheDocument();

    historyIsReady = true;
    await user.click(retry);
    expect(await findStatus('Rejected')).toBeInTheDocument();
    expect(lookup).toHaveBeenCalledTimes(lookupsAtClosure);
  });
});
