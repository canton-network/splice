// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.sv.onboarding

import com.digitalasset.canton.logging.pretty.{Pretty, PrettyPrinting}

final case class SvOnboardingSnapshotId(value: String) extends PrettyPrinting {
  override def pretty: Pretty[this.type] = prettyOfString(_.value)
}
