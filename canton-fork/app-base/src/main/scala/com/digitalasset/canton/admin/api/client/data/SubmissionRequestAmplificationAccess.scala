// Copyright © Splice contributors

package com.digitalasset.canton.admin.api.client.data

import com.digitalasset.canton.sequencing.SubmissionRequestAmplification as SubmissionRequestAmplificationInternal

object SubmissionRequestAmplificationAccess {
  implicit class `SubmissionRequestAmplification access`(
      private val self: SubmissionRequestAmplification
  ) extends AnyVal {
    def toInternal: SubmissionRequestAmplificationInternal = self.toInternal
  }
}
