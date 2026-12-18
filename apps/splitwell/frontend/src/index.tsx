// Copyright © Splice contributors
import { ErrorBoundary } from '@canton-network/splice-common-frontend';
import React from 'react';
import ReactDOM from 'react-dom/client';

import App from './App';
import './index.css';
import { SplitwellStaticConfigProvider } from './utils/config';

ReactDOM.createRoot(document.getElementById('root') as HTMLElement).render(
  <React.StrictMode>
    <ErrorBoundary>
      <SplitwellStaticConfigProvider>
        <App />
      </SplitwellStaticConfigProvider>
    </ErrorBoundary>
  </React.StrictMode>
);
