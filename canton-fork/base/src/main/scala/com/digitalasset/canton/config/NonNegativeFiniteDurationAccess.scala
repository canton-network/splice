// Copyright © Splice contributors

package com.digitalasset.canton.config

import pureconfig.{ConfigReader, ConfigWriter}

object NonNegativeFiniteDurationAccess {
  implicit val nonNegativeFiniteDurationReader: ConfigReader[NonNegativeFiniteDuration] =
    NonNegativeFiniteDuration.nonNegativeFiniteDurationReader

  implicit val nonNegativeFiniteDurationWriter: ConfigWriter[NonNegativeFiniteDuration] =
    NonNegativeFiniteDuration.nonNegativeFiniteDurationWriter
}
