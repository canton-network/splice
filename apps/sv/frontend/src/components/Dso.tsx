// Copyright © Splice contributors
import { SvClientProvider, DsoViewPrettyJSON } from '@canton-network/splice-common-frontend';
import React from 'react';
import 'react-json-pretty/themes/monikai.css';

import { useDsoInfos } from '../contexts/SvContext';
import { useMediatorStatus } from '../hooks/useMediatorStatus';
import { useSequencerStatus } from '../hooks/useSequencerStatus';
import { useDappModeConfig, useOperatorConfig } from '../utils';

const WithProvider: React.FC = () => {
  const dsoInfoQuery = useDsoInfos();
  const sequencerStatusQuery = useSequencerStatus();
  const mediatorStatusQuery = useMediatorStatus();
  return (
    <DsoViewPrettyJSON
      dsoInfoQuery={dsoInfoQuery}
      svInfoQuery={dsoInfoQuery}
      sequencerStatusQuery={sequencerStatusQuery}
      mediatorStatusQuery={mediatorStatusQuery}
    />
  );
};

// dApp mode: no SV app, so no status of the operator's sequencer and mediator.
const ReadOnlyDso: React.FC = () => {
  const dsoInfoQuery = useDsoInfos();
  return <DsoViewPrettyJSON dsoInfoQuery={dsoInfoQuery} svInfoQuery={dsoInfoQuery} />;
};

const OperatorDso: React.FC = () => {
  const config = useOperatorConfig();
  return (
    <SvClientProvider url={config.services.sv.url}>
      <WithProvider />
    </SvClientProvider>
  );
};

const DsoWithContexts: React.FC = () => (useDappModeConfig() ? <ReadOnlyDso /> : <OperatorDso />);

export default DsoWithContexts;
