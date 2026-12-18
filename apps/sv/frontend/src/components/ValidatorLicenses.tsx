// Copyright © Splice contributors
import { ValidatorLicenses } from '@canton-network/splice-common-frontend';
import React from 'react';
import { Box } from '@mui/material';

import { useDsoInfos } from '../contexts/SvContext';
import { useValidatorLicenses } from '../hooks/useValidatorLicenses';

const ValidatorLicensesWithContexts: React.FC = () => {
  return <ValidatorLicensesWithQueries />;
};

const ValidatorLicensesWithQueries: React.FC = () => {
  const validatorLicensesQuery = useValidatorLicenses(10);
  const dsoInfosQuery = useDsoInfos();

  return (
    <Box sx={{ mt: 4 }}>
      <ValidatorLicenses
        validatorLicensesQuery={validatorLicensesQuery}
        dsoInfosQuery={dsoInfosQuery}
      />
    </Box>
  );
};

export default ValidatorLicensesWithContexts;
