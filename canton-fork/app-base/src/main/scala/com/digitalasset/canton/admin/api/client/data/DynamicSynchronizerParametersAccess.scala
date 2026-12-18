// Copyright © Splice contributors

package com.digitalasset.canton.admin.api.client.data

import com.digitalasset.canton.config

object DynamicSynchronizerParametersAccess {
  implicit class `DynamicSynchronizerParameters access`(
      private val self: DynamicSynchronizerParameters
  ) extends AnyVal {
    def compatibleWithNewPreparationTimeRecordTimeTolerance(
        newPreparationTimeRecordTimeTolerance: config.NonNegativeFiniteDuration
    ): Boolean =
      self.compatibleWithNewPreparationTimeRecordTimeTolerance(
        newPreparationTimeRecordTimeTolerance
      )
  }
}
