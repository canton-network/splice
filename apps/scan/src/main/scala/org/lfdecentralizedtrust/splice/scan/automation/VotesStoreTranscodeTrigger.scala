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

import java.util.concurrent.atomic.AtomicBoolean
import scala.concurrent.{ExecutionContext, Future}

/** Converts the vote results that older app versions stored in the JSON of the Java codegen to the JSON of the
  * JSON Ledger API (see [[DbVotesStore.ChoiceResultFormat]]), in batches. When there are none left,
  * it records that in the key value store, so that it does not look for them again after a restart:
  * this app version only writes the new format.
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

  // Avoids reading the key value store on every poll once the conversion is complete
  private val complete = new AtomicBoolean(false)

  override protected def retrieveTasks()(implicit tc: TraceContext): Future[Seq[Task]] =
    if (complete.get()) Future.successful(Seq.empty)
    else {
      // Note: we don't need to wait for [[store.isBackfillingComplete]], as backfilled data is written using
      // the new format, independent of the version of peers serving the backfilling data.
      store.isTranscodingComplete().flatMap {
        case true =>
          complete.set(true)
          Future.successful(Seq.empty)
        case false =>
          store.listCodegenFormatResults(batchSize).map {
            case Seq() => Seq(MarkComplete)
            case rows => Seq(TranscodeBatch(rows))
          }
      }
    }

  override protected def completeTask(task: Task)(implicit tc: TraceContext): Future[TaskOutcome] =
    task match {
      case TranscodeBatch(rows) =>
        store.transcodeResults(rows).map { case (converted, failed) =>
          TaskSuccess(s"Converted $converted vote results, failed to convert $failed")
        }
      case MarkComplete =>
        store.markTranscodingComplete().map { _ =>
          complete.set(true)
          TaskSuccess("All vote results are converted")
        }
    }

  // The updates only touch rows that are still in the old format, so a task that was already done is a no-op
  override protected def isStaleTask(task: Task)(implicit tc: TraceContext): Future[Boolean] =
    Future.successful(false)
}

object VotesStoreTranscodeTrigger {

  val DefaultBatchSize = 100

  sealed trait Task extends PrettyPrinting with Product with Serializable

  final case class TranscodeBatch(rows: Seq[DbVotesStore.CodegenFormatResult]) extends Task {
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
