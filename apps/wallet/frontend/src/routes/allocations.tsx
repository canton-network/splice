// Copyright © Splice contributors
import React from 'react';
import CreateAllocation from '../components/CreateAllocation';
import { Box } from '@mui/material';
import ListAllocationRequests from '../components/ListAllocationRequests';
import ListAllocations from '../components/ListAllocations';

const Allocations: React.FC = () => (
  <Box sx={{ marginTop: 4 }}>
    <ListAllocationRequests />
    <ListAllocations />
    <CreateAllocation />
  </Box>
);
export default Allocations;
