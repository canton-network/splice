// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.environment

abstract class SynchronizerNode(
    val sequencerAdminConnection: SequencerAdminConnection
) {}

object SynchronizerNode {

  case class LocalSynchronizerNodes[T](
      current: T,
      successor: Option[T],
      legacy: Option[T],
      additionalLegacy: Seq[T],
  )
}
