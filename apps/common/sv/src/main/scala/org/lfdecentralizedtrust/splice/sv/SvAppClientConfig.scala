// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.sv

import org.lfdecentralizedtrust.splice.config.{HttpClientConfig, NetworkAppClientConfig}

case class SvAppClientConfig(
    adminApi: NetworkAppClientConfig
) extends HttpClientConfig {
  override def clientAdminApi: NetworkAppClientConfig = adminApi
}
