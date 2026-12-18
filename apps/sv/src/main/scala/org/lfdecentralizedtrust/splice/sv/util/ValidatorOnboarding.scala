// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.sv.util

import org.lfdecentralizedtrust.splice.codegen.java.splice.validatoronboarding as vo
import org.lfdecentralizedtrust.splice.util.Contract

final case class ValidatorOnboarding(
    encodedSecret: String,
    contract: Contract[vo.ValidatorOnboarding.ContractId, vo.ValidatorOnboarding],
)
