// Copyright © Splice contributors
import * as React from 'react';

import Link from '@mui/material/Link';
import Typography from '@mui/material/Typography';

const currentYear = new Date().getFullYear();

const Copyright: React.FC = () => (
  <Typography
    variant="body1"
    align="center"
    sx={{ color: 'text.secondary', position: 'relative', bottom: 0, margin: 2, padding: 2 }}
  >
    {'Copyright © '}
    <Link color="inherit" href="https://digitalasset.com/">
      Digital Asset
    </Link>{' '}
    {currentYear}.
  </Typography>
);

export default Copyright;
