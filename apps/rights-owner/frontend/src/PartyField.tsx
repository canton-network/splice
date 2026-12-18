// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { type JSX, useEffect, useId, useState } from 'react';

import { errorMessage, isParty } from './model';
import { useScanProxy } from './ScanProxyContext';

type Props = {
  label: string;
  value: string;
  onChange: (value: string) => void;
};

export function PartyField({ label, value, onChange }: Props): JSX.Element {
  const proxy = useScanProxy();
  const id = useId();
  const [results, setResults] = useState<{ name: string; user: string }[]>([]);
  const [message, setMessage] = useState('');
  const [focused, setFocused] = useState(false);

  useEffect(() => {
    setResults([]);
    setMessage('');
    const name = value.trim();
    if (!focused || !name || name.includes('::')) return;
    const controller = new AbortController();
    const timer = window.setTimeout(async () => {
      try {
        const [matches, exact] = await Promise.all([
          proxy.search(name, controller.signal),
          proxy.lookup(name, controller.signal),
        ]);
        if (controller.signal.aborted) return;
        setResults(
          exact ? [exact, ...matches.filter(entry => entry.name !== exact.name)] : matches
        );
        if (!matches.length && !exact) setMessage('No matching ANS name.');
      } catch (error) {
        if (!controller.signal.aborted) setMessage(errorMessage(error));
      }
    }, 250);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [focused, proxy, value]);

  return (
    <div
      className="party-field"
      onBlur={event => {
        if (!event.currentTarget.contains(event.relatedTarget)) setFocused(false);
      }}
      onKeyDown={event => {
        if (event.key === 'Escape') setFocused(false);
      }}
    >
      <label htmlFor={id}>{label}</label>
      <input
        id={id}
        value={value}
        placeholder="ANS name or party ID"
        autoComplete="off"
        onFocus={() => setFocused(true)}
        onChange={event => onChange(event.target.value)}
      />
      {focused && results.length > 0 && !isParty(value) && (
        <ul className="suggestions" aria-label="ANS matches">
          {results.map(entry => (
            <li key={entry.name}>
              <button
                type="button"
                onClick={() => {
                  onChange(entry.user);
                  setFocused(false);
                }}
              >
                {entry.name}
              </button>
            </li>
          ))}
        </ul>
      )}
      {message && <small role="status">{message}</small>}
    </div>
  );
}
