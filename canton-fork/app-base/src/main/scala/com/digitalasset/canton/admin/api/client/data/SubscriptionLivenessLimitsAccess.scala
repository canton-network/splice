// Copyright © Splice contributors

package com.digitalasset.canton.admin.api.client.data

import com.digitalasset.canton.sequencing.SubscriptionLivenessLimits as SubscriptionLivenessLimitsInternal

object SubscriptionLivenessLimitsAccess {
  implicit class `SubscriptionLivenessLimits access`(
      private val self: SubscriptionLivenessLimits
  ) extends AnyVal {
    def toInternal: SubscriptionLivenessLimitsInternal = self.toInternal
  }
}
