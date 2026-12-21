// Copyright © Splice contributors
import { ErrorBoundary } from '@canton-network/splice-common-frontend';
import React from 'react';
import ReactDOM from 'react-dom/client';

import App from './App';
import { AnsConfigProvider } from './utils';

ReactDOM.createRoot(document.getElementById('root') as HTMLElement).render(
  <ErrorBoundary>
    <AnsConfigProvider>
      <React.StrictMode>
        <App />
      </React.StrictMode>
    </AnsConfigProvider>
  </ErrorBoundary>
);
