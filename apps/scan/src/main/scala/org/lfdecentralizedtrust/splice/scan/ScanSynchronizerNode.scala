// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.scan

import org.lfdecentralizedtrust.splice.environment.{SequencerAdminConnection, SynchronizerNode}
import org.lfdecentralizedtrust.splice.scan.sequencer.SequencerTrafficClient

final class ScanSynchronizerNode(
    override val sequencerAdminConnection: SequencerAdminConnection,
    val sequencerTrafficClient: SequencerTrafficClient,
) extends SynchronizerNode(sequencerAdminConnection)
    with AutoCloseable {
  override def close(): Unit = {
    sequencerAdminConnection.close()
  }
}
