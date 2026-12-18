// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.store.events

import org.lfdecentralizedtrust.splice.codegen.java.splice.dsorules.DsoRules
import org.lfdecentralizedtrust.splice.util.ExerciseNodeCompanion

object DsoRulesCloseVoteRequest
    extends ExerciseNodeCompanion.Mk(
      template = DsoRules.COMPANION,
      choice = DsoRules.CHOICE_DsoRules_CloseVoteRequest,
    )
