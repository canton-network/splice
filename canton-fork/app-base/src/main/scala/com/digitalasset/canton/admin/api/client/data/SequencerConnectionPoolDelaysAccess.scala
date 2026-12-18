// Copyright © Splice contributors

package com.digitalasset.canton.admin.api.client.data

import com.digitalasset.canton.sequencing.SequencerConnectionPoolDelays as SequencerConnectionPoolDelaysInternal

object SequencerConnectionPoolDelaysAccess {
  implicit class `SequencerConnectionPoolDelays access`(
      private val self: SequencerConnectionPoolDelays
  ) extends AnyVal {
    def toInternal: SequencerConnectionPoolDelaysInternal = self.toInternal
  }
}
