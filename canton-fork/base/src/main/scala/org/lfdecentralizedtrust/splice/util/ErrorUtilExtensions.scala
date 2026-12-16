// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.util

import com.digitalasset.canton.logging.ErrorLoggingContext
import com.digitalasset.canton.util.ErrorUtil
import io.grpc.{Status, StatusRuntimeException}

object ErrorUtilExtensions {
  implicit class `ErrorUtil extensions`(private val self: ErrorUtil.type) extends AnyVal {

    /** Like [[ErrorUtil.internalError]], but throws a gRPC `INTERNAL` status with `msg`. */
    def internalErrorGrpc(msg: String)(implicit loggingContext: ErrorLoggingContext): Nothing =
      self.internalError(new StatusRuntimeException(Status.INTERNAL.withDescription(msg)))
  }
}
