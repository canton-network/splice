package org.lfdecentralizedtrust.splice.util

import com.digitalasset.canton.BaseTest
import org.lfdecentralizedtrust.splice.codegen.java.splice.amulet.FeaturedAppRight
import org.scalatest.wordspec.AnyWordSpec

import java.util.Optional
import scala.jdk.OptionConverters.*

class FeaturedAppRightUtilTest extends AnyWordSpec with BaseTest {
  private def right(providerIsObserver: Option[Boolean]) =
    new FeaturedAppRight(
      "dso",
      "provider",
      Optional.empty(),
      Optional.empty(),
      Optional.empty(),
      Optional.empty(),
      providerIsObserver.map(Boolean.box).toJava,
    )

  "providerIsObserver" should {
    Seq(None -> true, Some(true) -> true, Some(false) -> false).foreach {
      case (providerIsObserver, expected) =>
        s"return $expected when providerIsObserver = $providerIsObserver" in {
          FeaturedAppRightUtil.providerIsObserver(right(providerIsObserver)) shouldBe expected
        }
    }
  }
}
