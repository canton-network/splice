# SV Rights Owner dApp

From the repository root, generate, link and compile the OpenAPI client and install
the npm workspaces using the repository's dev shell:

```sh
direnv exec . sbt -batch "apps-common-frontend/bundle"
npm --prefix apps run start --workspace @canton-network/splice-rights-owner-frontend
```

Open the local URL printed by Vite. Rerun the setup command after switching to a
branch that changes the Validator Scan Proxy API or frontend dependencies.

### DA-2 local fixture

With wall-clock Canton, the two SV backends, and Wallet Gateway already running,
seed the fixture from the repository root:

```sh
direnv exec . ./scripts/sv-weights-migration/make-local-sv-rights-owner.py --two-owners
```

For a new local network, start Canton with `direnv exec . ./start-canton.sh -d -w`.
Then run `direnv exec . ./scripts/start-backends-for-local-frontend-testing-with-wallet.sh -l`
in a separate terminal and wait for both SVs to initialize before seeding. The
Wallet Gateway wrapper uses a built `../wallet` checkout by default. Set
`WALLET_REPO` if yours is elsewhere.

Add `--check` to the fixture command to inspect the ledger without submitting
commands. Once both contracts are visible in Scan, use the local Wallet Gateway
at `http://localhost:3030/api/v0/dapp` and sign in as `sv1_validator_wallet_user`
for `digital-asset-2`. Both owner contracts have two assignments and share the
same DA-2 assignment ID and payload.

The Vite dev server forwards `/api/validator` requests to the local SV1 Validator
at `http://127.0.0.1:5103`. Set `VALIDATOR_PROXY_TARGET` to a different
Validator origin if needed. The proxy preserves the `/api/validator` path.

Edit `public/config.js` for local development or the deployed `config.js` to
configure the app without rebuilding. Vite variables set in the environment or
in `apps/rights-owner/frontend/.env.local` override the corresponding runtime
settings.

| Runtime setting                    | Vite override                                          | Purpose                                                                                                 |
| ---------------------------------- | ------------------------------------------------------ | ------------------------------------------------------------------------------------------------------- |
| `services.validator.url`           | `VITE_VALIDATOR_API_URL`                               | Validator API base URL, ending in `/api/validator`. Defaults to the same-origin `/api/validator` proxy. |
| `services.walletGateway.rpcUrl`    | `VITE_WALLET_GATEWAY_RPC_URL`                          | Optional Wallet Gateway JSON-RPC endpoint to include in the wallet picker.                              |
| `services.walletGateway.networkId` | `VITE_WALLET_NETWORK_ID`                               | When set, the selected wallet account must belong to this network.                                      |
| `auth.authority`, `auth.clientId`  | `VITE_VALIDATOR_AUTHORITY`, `VITE_VALIDATOR_CLIENT_ID` | OIDC issuer and public client ID for validator sign-in. Register the dApp's URL as a redirect URI.      |
| `auth.audience`                    | `VITE_VALIDATOR_AUDIENCE`                              | OAuth audience expected by the validator, when required by the identity provider.                       |

The Validator must expose the rights-owner endpoint through its Scan Proxy and
allow requests from the dApp origin. The Wallet Gateway must serve the same
network, allow the dApp origin, and have access to the governance package.
If OIDC sign-in is unconfigured, the dApp uses the wallet network access token
when the Gateway supplies one accepted by the Validator.

After running the setup step, build from the repository root:

```sh
npm --prefix apps run build --workspace @canton-network/splice-rights-owner-frontend
```

Serve `apps/rights-owner/frontend/build/` over HTTP. For same-origin deployment,
route `/api/validator` to the Validator.
