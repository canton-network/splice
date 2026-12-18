// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

window.splice_config = {
  services: {
    validator: {
      url: '/api/validator',
    },
    walletGateway: {
      // rpcUrl: 'https://wallet.example.com/api/v0/dapp',
      // networkId: 'local',
    },
  },
  // Configure OIDC here if the wallet does not supply a validator access token.
  // auth: {
  //   authority: 'https://login.example.com',
  //   clientId: 'rights-owner',
  //   audience: 'https://validator.example.com',
  // },
};
