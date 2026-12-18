// Copyright © Splice contributors

package com.digitalasset.canton.config

import pureconfig.{ConfigReader, ConfigWriter}

object PositiveFiniteDurationAccess {
  implicit val positiveFiniteDurationReader: ConfigReader[PositiveFiniteDuration] =
    PositiveFiniteDuration.positiveFiniteDurationReader

  implicit val positiveFiniteDurationWriter: ConfigWriter[PositiveFiniteDuration] =
    PositiveFiniteDuration.positiveFiniteDurationWriter
}
