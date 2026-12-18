// Copyright © Splice contributors
import { ErrorBoundary } from '@canton-network/splice-common-frontend';
import React from 'react';
import ReactDOM from 'react-dom/client';

import App from './App';
import { worker } from './__tests__/mocks/browser';
import { ScanConfigProvider } from './utils';

async function deferRender() {
  if (import.meta.env.MODE === 'testing') {
    await worker.start();
  }
}

void deferRender().then(() => {
  ReactDOM.createRoot(document.getElementById('root') as HTMLElement).render(
    <React.StrictMode>
      <ErrorBoundary>
        <ScanConfigProvider>
          <App />
        </ScanConfigProvider>
      </ErrorBoundary>
    </React.StrictMode>
  );
});
