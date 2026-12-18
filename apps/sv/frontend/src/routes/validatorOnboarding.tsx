// Copyright © Splice contributors
import { Box, Divider } from '@mui/material';

import ValidatorLicenses from '../components/ValidatorLicenses';
import ValidatorOnboardingSecrets from '../components/ValidatorOnboardingSecrets';

const ValidatorOnboarding: React.FC = () => {
  return (
    <Box sx={{ p: 4 }}>
      <ValidatorOnboardingSecrets />
      <Divider sx={{ position: 'absolute', left: 0, width: '100vw' }} />
      <ValidatorLicenses />
    </Box>
  );
};

export default ValidatorOnboarding;
