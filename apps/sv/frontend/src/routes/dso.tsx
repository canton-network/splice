// Copyright © Splice contributors
import * as React from 'react';
import DsoView from '../components/Dso';
import { Box } from '@mui/material';

const Dso: React.FC = () => {
  return (
    <Box sx={{ p: 4 }}>
      <DsoView />
    </Box>
  );
};

export default Dso;
