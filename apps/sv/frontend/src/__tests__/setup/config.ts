// Copyright © Splice contributors

// TODO(#986) -- remove duplication from default config

const config = {
  // URL of SV API.
  // Edit this to match the SV you're trying to connect to.
  // Note that this gets overwritten in `start-frontends.sh`.
  // HMAC256-based auth with browser self-signed tokens
  auth: {
    algorithm: 'hs-256-unsafe',
    secret: 'test',
    token_audience: 'https://sv.example.com',
  },

  services: {
    sv: {
      url: 'http://localhost:5014/api/sv',
    },
  },
  spliceInstanceNames: {
    amuletName: 'Teluma',
    amuletNameAcronym: 'TLM',
    nameServiceName: 'Teluma Name Service',
    nameServiceNameAcronym: 'TNS',
    networkFaviconUrl: 'https://www.hyperledger.org/hubfs/hyperledgerfavicon.png',
    networkName: 'Ecilps',
  },
};

export { config };
