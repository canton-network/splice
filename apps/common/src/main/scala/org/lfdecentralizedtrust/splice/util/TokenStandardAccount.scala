// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.util

import org.lfdecentralizedtrust.splice.codegen.java.splice.api.token.holdingv2

import scala.jdk.OptionConverters.*

object TokenStandardAccount {

  def tryGetRegularAccountOwner(account: holdingv2.Account): String = {
    account.owner.toScala.getOrElse(
      throw new IllegalArgumentException(
        s"expected regular account, but got a special account without an owner: $account"
      )
    )
  }

  def accountOwnerForV1(account: holdingv2.Account): String =
    account.owner.toScala.getOrElse(TokenStandardMetadata.specialAccountOwnerStubV1)

}
