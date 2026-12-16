// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.config

import org.apache.pekko.http.scaladsl.model.Uri
import com.daml.tls.TlsClientConfig
import com.digitalasset.canton.config.KeepAliveClientConfig

/** A client configuration to a corresponding server configuration
  *  @see [[com.digitalasset.canton.config.ClientConfig]]
  */
case class NetworkAppClientConfig(
    url: Uri,
    tls: Option[TlsClientConfig] = None,
    keepAliveClient: Option[KeepAliveClientConfig] = Some(KeepAliveClientConfig()),
)

trait NetworkAppNodeConfig {
  def clientAdminApi: NetworkAppClientConfig
}
