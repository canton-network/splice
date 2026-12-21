// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.environment

import com.daml.ledger.javaapi.data.Command
import com.digitalasset.canton.config.NonNegativeFiniteDuration
import com.digitalasset.canton.discard.Implicits.DiscardOps
import com.digitalasset.canton.logging.NamedLoggerFactory
import com.digitalasset.canton.time.Clock
import com.digitalasset.canton.topology.PartyId
import com.digitalasset.canton.tracing.TraceContext
import org.apache.pekko.actor.ActorSystem
import org.lfdecentralizedtrust.splice.config.CircuitBreakerConfig
import org.lfdecentralizedtrust.splice.environment.ledger.api.{DedupConfig, LedgerClient}
import org.lfdecentralizedtrust.splice.environment.ledger.api.LedgerClient.SubmitAndWaitFor
import org.lfdecentralizedtrust.splice.util.{DisclosedContracts, SpliceCircuitBreaker}
import org.mockito.{ArgumentMatchersSugar, MockitoSugar}

import java.util.concurrent.atomic.AtomicReference
import scala.concurrent.{ExecutionContext, ExecutionContextExecutor, Future}

/** A ledger connection for unit tests. It accepts every submission that only waits for its completion
  * (`yieldUnit`), and records the submitted commands.
  */
class RecordingLedgerConnection(
    clock: Clock,
    retryProvider: RetryProvider,
    loggerFactory: NamedLoggerFactory,
)(implicit as: ActorSystem, ec: ExecutionContextExecutor)
    extends MockitoSugar
    with ArgumentMatchersSugar {

  private val submissions = new AtomicReference(Seq.empty[Seq[Command]])

  private val ledgerClient = mock[LedgerClient]
  when(
    ledgerClient.submitAndWait[Long](
      any[String],
      any[String],
      any[String],
      any[DedupConfig],
      any[Seq[String]],
      any[Seq[String]],
      any[Seq[Command]],
      any[DisclosedContracts],
      any[SubmitAndWaitFor[Long]],
      any[Option[NonNegativeFiniteDuration]],
      any[Seq[String]],
    )(any[ExecutionContext], any[TraceContext])
  ).thenAnswer {
    (
        _: String,
        _: String,
        _: String,
        _: DedupConfig,
        _: Seq[String],
        _: Seq[String],
        commands: Seq[Command],
    ) =>
      submissions.updateAndGet(_ :+ commands).discard
      Future.successful(1L)
  }

  /** The commands of each submission so far. */
  def submitted: Seq[Seq[Command]] = submissions.get()

  val connection: SpliceLedgerConnection = new SpliceLedgerConnection(
    ledgerClient,
    "test-user",
    loggerFactory,
    retryProvider,
    new AtomicReference(Seq.empty),
    new AtomicReference(Seq.empty),
    new AtomicReference(None),
    _ => Future.unit,
    SpliceCircuitBreaker(
      "test",
      CircuitBreakerConfig.never,
      clock,
      PartyId.tryFromProtoPrimitive("dso::namespace"),
      loggerFactory,
    )(as.scheduler, ec),
  )
}
