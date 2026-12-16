// Copyright © Splice contributors
import { Box, Container } from '@mui/material';

import Layout from '../components/Layout';
import ListAmuletPriceVotes from '../components/votes/ListAmuletPriceVotes';
import { MedianAmuletPrice } from '../components/MedianAmuletPrice';
import { useScanConfig } from '../utils';

const AmuletPriceVotes: React.FC = () => {
  const config = useScanConfig();

  return (
    <Layout>
      <Box sx={{ bgcolor: 'colors.neutral.15', flex: 1 }}>
        <Container maxWidth="lg" sx={{ marginTop: 2 }}>
          <MedianAmuletPrice amuletName={config.spliceInstanceNames.amuletName} />
          <ListAmuletPriceVotes />
        </Container>
      </Box>
    </Layout>
  );
};

export default AmuletPriceVotes;
