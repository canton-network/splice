// Copyright © Splice contributors

package com.digitalasset.canton.crypto

object SigningKeyUsageAccess {
  implicit class `SigningKeyUsage access`(private val self: SigningKeyUsage.type) extends AnyVal {
    def ProofOfOwnership: SigningKeyUsage = self.ProofOfOwnershipOnly.head1
  }
}
