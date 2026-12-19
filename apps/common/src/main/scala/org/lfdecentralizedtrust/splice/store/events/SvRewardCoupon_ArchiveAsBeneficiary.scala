// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.store.events

import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet
import org.lfdecentralizedtrust.splice.util.ExerciseNodeCompanion

object SvRewardCoupon_ArchiveAsBeneficiary
    extends ExerciseNodeCompanion.Mk(
      template = amulet.SvRewardCoupon.COMPANION,
      choice = amulet.SvRewardCoupon.CHOICE_SvRewardCoupon_ArchiveAsBeneficiary,
    )
