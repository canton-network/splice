// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.scan.automation

import com.digitalasset.canton.logging.pretty.{Pretty, PrettyPrinting}
import com.digitalasset.canton.tracing.TraceContext
import io.opentelemetry.api.trace.Tracer
import org.apache.pekko.stream.Materializer
import org.lfdecentralizedtrust.splice.automation.{
  PollingParallelTaskExecutionTrigger,
  TaskOutcome,
  TaskSuccess,
  TriggerContext,
}
import org.lfdecentralizedtrust.splice.scan.store.db.DbVotesStore
import org.lfdecentralizedtrust.splice.store.Limit

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Future}

/** Converts the vote results that older app versions stored in the JSON of the Java codegen to the JSON of the
  * JSON Ledger API (see [[DbVotesStore.ChoiceResultFormat]]), in batches. When there are none left,
  * it records that in the key value store, so that it does not look for them again after a restart:
  * this app version only writes the new format.
  *
  * Converting a result is expected to always succeed, a failure is a bug. Results that could not be converted,
  * by this trigger or when they were ingested, are logged as errors, and converted again once after every start
  * of the app, so that a version with a fix converts them. [[DbVotesStore.convertResults]] counts each failure in
  * [[org.lfdecentralizedtrust.splice.scan.metrics.VotesStoreConversionMetrics.failedConversions]],
  * which starts at 0 with the app.
  */
class VotesStoreTranscodeTrigger(
    store: DbVotesStore,
    batchSize: Int,
    override protected val context: TriggerContext,
)(implicit
    override val ec: ExecutionContext,
    override val tracer: Tracer,
    mat: Materializer,
) extends PollingParallelTaskExecutionTrigger[VotesStoreTranscodeTrigger.Task] {
  import VotesStoreTranscodeTrigger.*

  private val retriedFailedConversions = new AtomicBoolean(false)

  // Avoids reading the key value store on every poll once the conversion is complete
  private val complete = new AtomicBoolean(false)

  override protected def retrieveTasks()(implicit tc: TraceContext): Future[Seq[Task]] =
    if (!retriedFailedConversions.get()) Future.successful(Seq(RetryFailedConversions))
    else if (complete.get()) Future.successful(Seq.empty)
    else {
      // Note: we don't need to wait for [[store.isBackfillingComplete]], as backfilled data is written using
      // the new format, independent of the version of peers serving the backfilling data.
      store.isTranscodingComplete().flatMap {
        case true =>
          complete.set(true)
          Future.successful(Seq.empty)
        case false =>
          store
            .listUnconvertedResults(failed = false, batchSize)
            .map {
              case Seq() => Seq(MarkComplete)
              case rows => Seq(TranscodeBatch(rows))
            }
      }
    }

  override protected def completeTask(task: Task)(implicit tc: TraceContext): Future[TaskOutcome] =
    task match {
      case RetryFailedConversions =>
        for {
          // Failures are not expected, so they are only retried up to a limit
          rows <- store.listUnconvertedResults(failed = true, Limit.DefaultMaxPageSize)
          (converted, failed) <- store.convertResults(rows)
        } yield {
          retriedFailedConversions.set(true)
          TaskSuccess(
            s"Converted $converted vote results that failed to convert before, failed to convert $failed again"
          )
        }
      case TranscodeBatch(rows) =>
        store.convertResults(rows).map { case (converted, failed) =>
          TaskSuccess(s"Converted $converted vote results, failed to convert $failed")
        }
      case MarkComplete =>
        store.markTranscodingComplete().map { _ =>
          complete.set(true)
          TaskSuccess("All vote results are converted")
        }
    }

  // The updates only touch rows that are still in the format that was read,
  // so a task that was already done is a no-op
  override protected def isStaleTask(task: Task)(implicit tc: TraceContext): Future[Boolean] =
    Future.successful(false)
}

object VotesStoreTranscodeTrigger {

  val DefaultBatchSize = 100

  sealed trait Task extends PrettyPrinting with Product with Serializable

  case object RetryFailedConversions extends Task {
    override def pretty: Pretty[this.type] = prettyOfObject[RetryFailedConversions.type]
  }

  final case class TranscodeBatch(rows: Seq[DbVotesStore.UnconvertedResult]) extends Task {
    override def pretty: Pretty[this.type] = prettyOfClass(
      param("size", _.rows.size),
      paramIfNonEmpty(
        "first",
        _.rows.headOption.map(r => s"${r.recordTime}/${r.eventNumber}".unquoted),
      ),
    )
  }

  case object MarkComplete extends Task {
    override def pretty: Pretty[this.type] = prettyOfObject[MarkComplete.type]
  }
}
