// Copyright © Splice contributors

package com.digitalasset.canton.crypto

import com.google.protobuf.ByteString

object SigningPublicKeyAccess {
  implicit class `SigningPublicKey access`(private val self: SigningPublicKey) extends AnyVal {
    def key: ByteString = self.key
  }
}
