// Copyright © Splice contributors

import * as React from 'react';
import { ErrorBoundary } from '@canton-network/splice-common-frontend';
import ReactDOM from 'react-dom/client';
import { Toaster } from 'sonner';

import App from './App';
import { worker } from './__tests__/mocks/browser';
import { SvConfigProvider } from './utils';

async function deferRender() {
  if (import.meta.env.MODE === 'testing') {
    await worker.start();
  }
}

void deferRender().then(() => {
  ReactDOM.createRoot(document.getElementById('root') as HTMLElement).render(
    <React.StrictMode>
      <ErrorBoundary>
        <SvConfigProvider>
          <App />
          <Toaster richColors />
        </SvConfigProvider>
      </ErrorBoundary>
    </React.StrictMode>
  );
});
