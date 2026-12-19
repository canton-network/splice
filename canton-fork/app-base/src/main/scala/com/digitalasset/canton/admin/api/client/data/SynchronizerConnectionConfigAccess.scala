// Copyright © Splice contributors

package com.digitalasset.canton.admin.api.client.data

import com.digitalasset.canton.participant.synchronizer.SynchronizerConnectionConfig as SynchronizerConnectionConfigInternal

object SynchronizerConnectionConfigAccess {
  implicit class `SynchronizerConnectionConfig access`(
      private val self: SynchronizerConnectionConfig
  ) extends AnyVal {
    def toInternal: SynchronizerConnectionConfigInternal = self.toInternal
  }
}
