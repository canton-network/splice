// Copyright © Splice contributors

package com.digitalasset.canton.admin.api.client.data

import com.digitalasset.canton.protocol
import com.digitalasset.canton.version.ProtocolVersion

object SequencingParametersAccess {
  implicit class `SequencingParameters access`(private val self: SequencingParameters)
      extends AnyVal {
    def toInternal(protocolVersion: ProtocolVersion): protocol.SequencingParameters =
      self.toInternal(protocolVersion)
  }
}
