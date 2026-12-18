// Copyright © Splice contributors

package com.digitalasset.canton.console

import io.opentelemetry.api.trace.Tracer

object ConsoleEnvironmentAccess {
  implicit class `ConsoleEnvironment access`(private val self: ConsoleEnvironment) extends AnyVal {
    def tracer: Tracer = self.tracer
  }
}
