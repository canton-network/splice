// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.util

import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.FeaturedAppRight

import scala.jdk.OptionConverters.*

object FeaturedAppRightUtil {
  def providerIsObserver(right: FeaturedAppRight): Boolean =
    right.providerIsObserver.toScala != Some(false)
}
