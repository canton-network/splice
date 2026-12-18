// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.config

import com.digitalasset.canton.config.FullClientConfig

/** @param clientConfig Connection parameters
  * @param authConfig Auth tokens used by the app
  */
case class ClientConfigWithAuth(
    clientConfig: FullClientConfig,
    authConfig: AuthTokenSourceConfig,
)
