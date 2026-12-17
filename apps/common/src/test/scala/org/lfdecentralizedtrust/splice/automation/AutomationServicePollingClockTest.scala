package org.lfdecentralizedtrust.splice.automation

import com.digitalasset.canton.time.SimClock
import com.digitalasset.canton.{BaseTest, HasExecutionContext}
import org.lfdecentralizedtrust.splice.config.AutomationConfig
import org.lfdecentralizedtrust.splice.environment.RetryProvider
import org.lfdecentralizedtrust.splice.store.DomainTimeSynchronization
import org.lfdecentralizedtrust.splice.test.HasRetryProvider
import org.scalatest.wordspec.AnyWordSpec

import java.time.Duration
import java.util.UUID
import scala.jdk.CollectionConverters.*

class AutomationServicePollingClockTest
    extends AnyWordSpec
    with BaseTest
    with HasExecutionContext
    with HasRetryProvider {

  import AutomationServicePollingClockTest.*

  private def wallClockThreads(id: String): Seq[String] =
    Thread
      .getAllStackTraces()
      .keySet()
      .asScala
      .toSeq
      .filter(t => t.isAlive && t.getName.contains(id) && t.getName.contains("-wallclock"))
      .map(_.getName)

  "an automation service" should {

    "use one polling clock thread for all its triggers and stop it on close" in {
      val id = UUID.randomUUID().toString
      val service = new TestAutomationService(
        new SimClock(loggerFactory = loggerFactory),
        testRetryProvider,
        loggerFactory.append("automationService", id),
      )

      val contexts = Seq.fill(5)(service.newTriggerContext())
      contexts.foreach(
        _.pollingClock
          .scheduleAfter(_ => (), "start polling clock", Duration.ofMillis(100))
          .futureValueUS
      )

      withClue("wallclock threads while running") {
        wallClockThreads(id) should have size 1
      }

      service.close()

      eventually() {
        withClue("wallclock threads after close") {
          wallClockThreads(id) shouldBe empty
        }
      }
    }
  }
}

object AutomationServicePollingClockTest {

  private class TestAutomationService(
      clock: SimClock,
      retryProvider: RetryProvider,
      override protected val loggerFactory: com.digitalasset.canton.logging.NamedLoggerFactory,
  ) extends AutomationService(
        AutomationConfig(),
        clock,
        DomainTimeSynchronization.Noop,
        retryProvider,
      ) {
    override def companion: AutomationServiceCompanion = TestAutomationService

    def newTriggerContext(): TriggerContext = triggerContext
  }

  private object TestAutomationService extends AutomationServiceCompanion {
    override protected[this] def expectedTriggerClasses
        : Seq[AutomationServiceCompanion.TriggerClass] =
      Seq.empty
  }
}
