// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

import { createRoot } from 'react-dom/client';
import { AuthProvider, useAuth } from 'react-oidc-context';

import { App } from './App';
import { config } from './config';
import { errorMessage } from './model';
import './styles.css';

const { authority, clientId, audience } = config.auth;
const redirectUri = window.location.origin + window.location.pathname;

function AuthenticatedApp() {
  const auth = useAuth();
  return (
    <>
      {auth.error && (
        <p className="error" role="alert">
          {errorMessage(auth.error)}
        </p>
      )}
      <App
        accessToken={auth.isAuthenticated ? auth.user?.access_token : undefined}
        signIn={() => void auth.signinRedirect()}
      />
    </>
  );
}

createRoot(document.getElementById('root')!).render(
  authority && clientId ? (
    <AuthProvider
      authority={authority}
      client_id={clientId}
      redirect_uri={redirectUri}
      extraQueryParams={audience ? { audience } : undefined}
      onSigninCallback={() => window.history.replaceState(null, '', redirectUri)}
    >
      <AuthenticatedApp />
    </AuthProvider>
  ) : (
    <App />
  )
);
