// Copyright © Splice contributors
import { Copyright } from '@canton-network/splice-common-frontend';
import React from 'react';
import { Outlet } from 'react-router';

import { Layout } from '../components/Layout';

const Root: React.FC = () => {
  return (
    <Layout>
      <Outlet />
      <Copyright />
    </Layout>
  );
};
export default Root;
