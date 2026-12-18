// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.admin.http

import org.apache.pekko.http.scaladsl.marshalling.Marshaller
import org.apache.pekko.http.scaladsl.model.ResponseEntity

/* An implicit marshaller to prevent guardrail from panicking over a non-json ResponseEntity */
object ResponseEntityGuardrailSupport {
  implicit val responseEntityMarshaller: Marshaller[ResponseEntity, ResponseEntity] =
    Marshaller.opaque(identity)
}
