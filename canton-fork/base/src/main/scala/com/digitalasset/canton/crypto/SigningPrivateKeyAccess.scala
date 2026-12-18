// Copyright © Splice contributors

package com.digitalasset.canton.crypto

import com.google.protobuf.ByteString

object SigningPrivateKeyAccess {
  implicit class `SigningPrivateKey access`(private val self: SigningPrivateKey) extends AnyVal {
    def key: ByteString = self.key
  }
}
