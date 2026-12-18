// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan.config

import org.apache.pekko.http.scaladsl.model.Uri

case class CantonBftPeerConfig(
    p2pUrl: Uri
)
