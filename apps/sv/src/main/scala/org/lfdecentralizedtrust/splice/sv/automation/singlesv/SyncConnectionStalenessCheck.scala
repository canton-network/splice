// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.sv.automation.singlesv

import com.digitalasset.canton.tracing.TraceContext
import org.lfdecentralizedtrust.splice.environment.ParticipantAdminConnection

import scala.concurrent.{ExecutionContext, Future}

trait SyncConnectionStalenessCheck {

  def participantAdminConnection: ParticipantAdminConnection

  def isNotConnectedToSync()(implicit tc: TraceContext, ec: ExecutionContext): Future[Boolean] =
    participantAdminConnection.listConnectedSynchronizers().map(_.isEmpty)
}
