// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.config

import com.digitalasset.canton.BaseTest
import com.digitalasset.canton.config.FullClientConfig
import com.digitalasset.canton.config.RequireTypes.{NonNegativeInt, Port}
import com.digitalasset.canton.crypto.*
import com.digitalasset.canton.protocol.StaticSynchronizerParameters
import com.digitalasset.canton.protocol.StaticSynchronizerParametersAccess.*
import com.digitalasset.canton.version.ProtocolVersion
import com.digitalasset.nonempty.NonEmpty
import org.lfdecentralizedtrust.splice.sv.LocalSynchronizerNode
import org.scalatest.wordspec.AnyWordSpec

class StaticSynchronizerParametersOverridesTest extends AnyWordSpec with BaseTest {

  private val nodeConfig = SvSynchronizerNodeConfig(
    sequencer = SvSequencerConfig(
      adminApi = FullClientConfig(port = Port.tryCreate(5009)),
      internalApi = FullClientConfig(port = Port.tryCreate(5008)),
      externalPublicApiUrl = "http://localhost:5008",
    ),
    mediator = SvMediatorConfig(adminApi = FullClientConfig(port = Port.tryCreate(5007))),
    serial = None,
  )

  private def build(overrides: StaticSynchronizerParametersOverrides) =
    LocalSynchronizerNode.staticSynchronizerParameters(
      nodeConfig.copy(staticParametersOverrides = overrides),
      NonNegativeInt.one,
      ProtocolVersion.v37,
    )

  private val base: StaticSynchronizerParameters = build(StaticSynchronizerParametersOverrides())

  private val cryptoConfig = SvSynchronizerNodeConfig.staticParametersCryptoConfig
  private val defaultCryptoConfig = SvSynchronizerNodeConfig.defaultStaticParametersCryptoConfig

  "StaticSynchronizerParametersOverrides" should {

    "leave the parameters unchanged when no override is set" in {
      StaticSynchronizerParametersOverrides().applyTo(base) shouldBe Right(base)
      StaticSynchronizerParametersOverrides().validate(
        cryptoConfig,
        defaultCryptoConfig,
      ) shouldBe Right(())
    }

    "apply signing spec overrides" in {
      val algorithms: NonEmpty[Set[SigningAlgorithmSpec]] = NonEmpty(
        Set,
        SigningAlgorithmSpec.Ed25519: SigningAlgorithmSpec,
        SigningAlgorithmSpec.EcDsaSha256,
      )
      val keys: NonEmpty[Set[SigningKeySpec]] =
        NonEmpty(Set, SigningKeySpec.EcCurve25519: SigningKeySpec, SigningKeySpec.EcP256)
      val overrides = StaticSynchronizerParametersOverrides(
        requiredSigningAlgorithmSpecs = Some(algorithms),
        requiredSigningKeySpecs = Some(keys),
      )
      overrides.validate(cryptoConfig, defaultCryptoConfig) shouldBe Right(())
      val result = overrides.applyTo(base).value
      result.requiredSigningSpecs shouldBe RequiredSigningSpecs(algorithms, keys)
      result.copy(requiredSigningSpecs = base.requiredSigningSpecs) shouldBe base
    }

    "apply every other override" in {
      val encryptionAlgorithms: NonEmpty[Set[EncryptionAlgorithmSpec]] =
        NonEmpty(Set, EncryptionAlgorithmSpec.EciesHkdfHmacSha256Aes128Cbc: EncryptionAlgorithmSpec)
      val encryptionKeys: NonEmpty[Set[EncryptionKeySpec]] =
        NonEmpty(Set, EncryptionKeySpec.EcP256: EncryptionKeySpec)
      val symmetric: NonEmpty[Set[SymmetricKeyScheme]] =
        NonEmpty(Set, SymmetricKeyScheme.Aes128Gcm: SymmetricKeyScheme)
      val hashes: NonEmpty[Set[HashAlgorithm]] = NonEmpty(Set, HashAlgorithm.Sha256: HashAlgorithm)
      val keyFormats: NonEmpty[Set[CryptoKeyFormat]] =
        NonEmpty(Set, CryptoKeyFormat.DerX509Spki: CryptoKeyFormat, CryptoKeyFormat.DerPkcs8Pki)
      val signatureFormats: NonEmpty[Set[SignatureFormat]] =
        NonEmpty(Set, SignatureFormat.Der: SignatureFormat, SignatureFormat.Concat)
      val overrides = StaticSynchronizerParametersOverrides(
        requiredEncryptionAlgorithmSpecs = Some(encryptionAlgorithms),
        requiredEncryptionKeySpecs = Some(encryptionKeys),
        requiredSymmetricKeySchemes = Some(symmetric),
        requiredHashAlgorithms = Some(hashes),
        requiredCryptoKeyFormats = Some(keyFormats),
        requiredSignatureFormats = Some(signatureFormats),
        enableTransparencyChecks = Some(true),
      )
      overrides.validate(cryptoConfig, defaultCryptoConfig) shouldBe Right(())
      overrides.applyTo(base).value shouldBe base.copy(
        requiredEncryptionSpecs = RequiredEncryptionSpecs(encryptionAlgorithms, encryptionKeys),
        requiredSymmetricKeySchemes = symmetric,
        requiredHashAlgorithms = hashes,
        requiredCryptoKeyFormats = keyFormats,
        requiredSignatureFormats = signatureFormats,
        enableTransparencyChecks = true,
      )
    }

    "reject a signing algorithm without a matching required key spec" in {
      StaticSynchronizerParametersOverrides(
        requiredSigningAlgorithmSpecs =
          Some(NonEmpty(Set, SigningAlgorithmSpec.EcDsaSha384: SigningAlgorithmSpec)),
        requiredSigningKeySpecs = Some(NonEmpty(Set, SigningKeySpec.EcCurve25519: SigningKeySpec)),
      ).validate(cryptoConfig, defaultCryptoConfig).left.value should (include(
        "EC-DSA-SHA384"
      ) and include(
        "required-signing-key-specs"
      ))
    }

    "reject an encryption algorithm without a matching required key spec" in {
      StaticSynchronizerParametersOverrides(
        requiredEncryptionAlgorithmSpecs =
          Some(NonEmpty(Set, EncryptionAlgorithmSpec.RsaOaepSha256: EncryptionAlgorithmSpec)),
        requiredEncryptionKeySpecs =
          Some(NonEmpty(Set, EncryptionKeySpec.EcP256: EncryptionKeySpec)),
      ).validate(cryptoConfig, defaultCryptoConfig).left.value should (include(
        "RSA-OAEP-SHA256"
      ) and include(
        "required-encryption-key-specs"
      ))
    }

    "reject schemes the crypto config does not allow" in {
      // The default crypto config does not allow ML-DSA
      StaticSynchronizerParametersOverrides(
        requiredSigningKeySpecs = Some(NonEmpty(Set, SigningKeySpec.MlDsa65: SigningKeySpec))
      ).validate(defaultCryptoConfig, defaultCryptoConfig).left.value should (include(
        "ML-DSA-65"
      ) and include("required-signing-key-specs"))
    }

    "allow ML-DSA without enableExperimentalCrypto" in {
      val algorithms: NonEmpty[Set[SigningAlgorithmSpec]] =
        NonEmpty(
          Set,
          SigningAlgorithmSpec.Ed25519: SigningAlgorithmSpec,
          SigningAlgorithmSpec.MlDsa65,
        )
      val keys: NonEmpty[Set[SigningKeySpec]] =
        NonEmpty(Set, SigningKeySpec.EcCurve25519: SigningKeySpec, SigningKeySpec.MlDsa65)
      val overrides = StaticSynchronizerParametersOverrides(
        requiredSigningAlgorithmSpecs = Some(algorithms),
        requiredSigningKeySpecs = Some(keys),
      )
      overrides.validate(cryptoConfig, defaultCryptoConfig) shouldBe Right(())
      overrides.applyTo(base).value.requiredSigningSpecs shouldBe RequiredSigningSpecs(
        algorithms,
        keys,
      )
    }

    "not change the defaults through enableExperimentalCrypto" in {
      val overrides = StaticSynchronizerParametersOverrides(enableExperimentalCrypto = true)
      overrides.validate(cryptoConfig, defaultCryptoConfig) shouldBe Right(())
      overrides.applyTo(base) shouldBe Right(base)
    }

    "derive the pinned defaults" in {
      // The defaults are whatever Canton allows except PQC schemes, so a Canton upgrade can change
      // them. That would change the static parameters of the next synchronizer: decide whether to
      // adopt the change before updating the expected values.
      base.requiredSigningSpecs shouldBe RequiredSigningSpecs(
        NonEmpty(
          Set,
          SigningAlgorithmSpec.Ed25519: SigningAlgorithmSpec,
          SigningAlgorithmSpec.EcDsaSha256,
          SigningAlgorithmSpec.EcDsaSha384,
        ),
        NonEmpty(
          Set,
          SigningKeySpec.EcCurve25519: SigningKeySpec,
          SigningKeySpec.EcP256,
          SigningKeySpec.EcP384,
          SigningKeySpec.EcSecp256k1,
        ),
      )
      base.requiredEncryptionSpecs shouldBe RequiredEncryptionSpecs(
        NonEmpty(
          Set,
          EncryptionAlgorithmSpec.EciesHkdfHmacSha256Aes128Cbc: EncryptionAlgorithmSpec,
          EncryptionAlgorithmSpec.RsaOaepSha256,
        ),
        NonEmpty(Set, EncryptionKeySpec.EcP256: EncryptionKeySpec, EncryptionKeySpec.Rsa2048),
      )
      base.requiredSymmetricKeySchemes shouldBe NonEmpty(
        Set,
        SymmetricKeyScheme.Aes128Gcm: SymmetricKeyScheme,
      )
      base.requiredHashAlgorithms shouldBe NonEmpty(Set, HashAlgorithm.Sha256: HashAlgorithm)
      base.requiredCryptoKeyFormats shouldBe NonEmpty(
        Set,
        CryptoKeyFormat.Raw: CryptoKeyFormat,
        CryptoKeyFormat.DerX509Spki,
        CryptoKeyFormat.DerPkcs8Pki,
      )
      base.requiredSignatureFormats shouldBe NonEmpty(
        Set,
        SignatureFormat.Der: SignatureFormat,
        SignatureFormat.Concat,
      )
      base.enableTransparencyChecks shouldBe false
    }

    "be applied when building the parameters of a synchronizer node" in {
      build(
        StaticSynchronizerParametersOverrides(enableTransparencyChecks = Some(true))
      ) shouldBe base.copy(enableTransparencyChecks = true)
    }
  }
}
