// Copyright © Splice contributors

package com.digitalasset.canton.topology.admin.grpc

import com.digitalasset.canton.topology.SynchronizerId

object SynchronizerAccess {
  implicit class `Synchronizer access`(private val self: TopologyStoreId.Synchronizer)
      extends AnyVal {
    def logicalSynchronizerId: SynchronizerId = self.logicalSynchronizerId
  }
}
