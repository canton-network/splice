package org.lfdecentralizedtrust.splice.util

import org.scalatest.Tag

object Tags {
  // Don't run this test when testing against older Daml versions.
  object NoDamlCompatibilityCheck
      extends Tag("org.lfdecentralizedtrust.splice.util.scalatesttags.NoDamlCompatibilityCheck")
  // Don't run this test when testing against splice-amulet < 0.1.9
  object SpliceAmulet_0_1_9
      extends Tag("org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceAmulet_0_1_9")
  // Don't run this test when testing against splice-amulet < 0.1.14
  object SpliceAmulet_0_1_14
      extends Tag("org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceAmulet_0_1_14")
  // Don't run this test when testing against splice-amulet < 0.1.17
  object SpliceAmulet_0_1_17
      extends Tag("org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceAmulet_0_1_17")
  // Don't run this test when testing against splice-amulet < 0.1.19
  object SpliceAmulet_0_1_19
      extends Tag("org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceAmulet_0_1_19")
  // Don't run this test when testing against splice-dso-governance < 0.1.32
  object SpliceDsoGovernance_0_1_32
      extends Tag("org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceDsoGovernance_0_1_32")
  // Don't run this test when testing against splice-amulet < 0.1.25
  object SpliceAmulet_0_1_25
      extends Tag("org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceAmulet_0_1_25")
  // Don't run this test when testing against splice-dso-governance < 0.1.33
  object SpliceDsoGovernance_0_1_33
      extends Tag("org.lfdecentralizedtrust.splice.util.scalatesttags.SpliceDsoGovernance_0_1_33")
}
