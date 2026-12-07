// Copyright (c) 2024 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
// SPDX-License-Identifier: Apache-2.0

package org.lfdecentralizedtrust.splice.sv.config

import cats.syntax.either.*
import com.digitalasset.canton.config.CryptoConfig
import com.digitalasset.canton.crypto.*
import com.digitalasset.canton.protocol.StaticSynchronizerParameters
import com.digitalasset.canton.protocol.StaticSynchronizerParametersAccess.*
import com.digitalasset.canton.protocol.StaticSynchronizerParameters.InvalidStaticSynchronizerParameters
import com.digitalasset.nonempty.NonEmpty

/** Overrides for the static synchronizer parameters of a synchronizer initialized by this SV,
  * e.g., the successor of a logical synchronizer upgrade. Unset fields keep the value Splice
  * computes otherwise.
  *
  * All SVs must configure identical overrides: sequencers whose static parameters differ from
  * those of the other sequencers of the same synchronizer are rejected by their clients.
  */
final case class StaticSynchronizerParametersOverrides(
    requiredSigningAlgorithmSpecs: Option[NonEmpty[Set[SigningAlgorithmSpec]]] = None,
    requiredSigningKeySpecs: Option[NonEmpty[Set[SigningKeySpec]]] = None,
    requiredEncryptionAlgorithmSpecs: Option[NonEmpty[Set[EncryptionAlgorithmSpec]]] = None,
    requiredEncryptionKeySpecs: Option[NonEmpty[Set[EncryptionKeySpec]]] = None,
    requiredSymmetricKeySchemes: Option[NonEmpty[Set[SymmetricKeyScheme]]] = None,
    requiredHashAlgorithms: Option[NonEmpty[Set[HashAlgorithm]]] = None,
    requiredCryptoKeyFormats: Option[NonEmpty[Set[CryptoKeyFormat]]] = None,
    requiredSignatureFormats: Option[NonEmpty[Set[SignatureFormat]]] = None,
    enableTransparencyChecks: Option[Boolean] = None,
    // Lets the overrides above use schemes Canton marks as experimental; for testing only.
    // Does not change the defaults.
    enableExperimentalCrypto: Boolean = false,
) {

  def applyTo(base: StaticSynchronizerParameters): Either[String, StaticSynchronizerParameters] =
    // Binds every field so that a new field in Canton fails compilation here:
    // decide whether it should be overridable, then add a binder for it.
    base match {
      case StaticSynchronizerParameters(
            RequiredSigningSpecs(baseSigningAlgorithmSpecs, baseSigningKeySpecs),
            RequiredEncryptionSpecs(baseEncryptionAlgorithmSpecs, baseEncryptionKeySpecs),
            baseRequiredSymmetricKeySchemes,
            baseRequiredHashAlgorithms,
            baseRequiredCryptoKeyFormats,
            baseRequiredSignatureFormats,
            _, // topologyChangeDelay: configured via `topology-change-delay-duration`
            baseEnableTransparencyChecks,
            _, // protocolVersion: set by the DSO LSU schedule
            _, // serial: set by the DSO LSU schedule or the `serial` config
            _, // synchronizerLimits: configured via `synchronizer-limits`
          ) =>
        Either
          .catchOnly[InvalidStaticSynchronizerParameters](
            base.copy(
              requiredSigningSpecs = RequiredSigningSpecs(
                requiredSigningAlgorithmSpecs.getOrElse(baseSigningAlgorithmSpecs),
                requiredSigningKeySpecs.getOrElse(baseSigningKeySpecs),
              ),
              requiredEncryptionSpecs = RequiredEncryptionSpecs(
                requiredEncryptionAlgorithmSpecs.getOrElse(baseEncryptionAlgorithmSpecs),
                requiredEncryptionKeySpecs.getOrElse(baseEncryptionKeySpecs),
              ),
              requiredSymmetricKeySchemes =
                requiredSymmetricKeySchemes.getOrElse(baseRequiredSymmetricKeySchemes),
              requiredHashAlgorithms = requiredHashAlgorithms.getOrElse(baseRequiredHashAlgorithms),
              requiredCryptoKeyFormats =
                requiredCryptoKeyFormats.getOrElse(baseRequiredCryptoKeyFormats),
              requiredSignatureFormats =
                requiredSignatureFormats.getOrElse(baseRequiredSignatureFormats),
              enableTransparencyChecks =
                enableTransparencyChecks.getOrElse(baseEnableTransparencyChecks),
            )
          )
          .leftMap(err => s"Invalid static synchronizer parameter overrides: ${err.getMessage}")
    }

  /** Checks the overrides against the schemes allowed by `cryptoConfig` and that every required
    * algorithm supports at least one required key spec, where unset fields keep the values derived
    * from `defaultCryptoConfig`. Independent of the protocol version, so it can run when the config
    * is loaded.
    */
  def validate(
      cryptoConfig: CryptoConfig,
      defaultCryptoConfig: CryptoConfig,
  ): Either[String, Unit] =
    for {
      defaults <- CryptoSchemes.fromConfig(defaultCryptoConfig)
      allowed <- CryptoSchemes.fromConfig(
        cryptoConfig.copy(enableExperimental = enableExperimentalCrypto)
      )
      signingAlgorithms <- checkOverride(
        "required-signing-algorithm-specs",
        requiredSigningAlgorithmSpecs,
        allowed.signingSchemes.algorithmSpecs.allowed,
        defaults.signingSchemes.algorithmSpecs.allowed,
      )
      signingKeys <- checkOverride(
        "required-signing-key-specs",
        requiredSigningKeySpecs,
        allowed.signingSchemes.keySpecs.allowed,
        defaults.signingSchemes.keySpecs.allowed,
      )
      encryptionAlgorithms <- checkOverride(
        "required-encryption-algorithm-specs",
        requiredEncryptionAlgorithmSpecs,
        allowed.encryptionSchemes.algorithmSpecs.allowed,
        defaults.encryptionSchemes.algorithmSpecs.allowed,
      )
      encryptionKeys <- checkOverride(
        "required-encryption-key-specs",
        requiredEncryptionKeySpecs,
        allowed.encryptionSchemes.keySpecs.allowed,
        defaults.encryptionSchemes.keySpecs.allowed,
      )
      _ <- checkOverride(
        "required-symmetric-key-schemes",
        requiredSymmetricKeySchemes,
        allowed.symmetricKeySchemes.allowed,
        defaults.symmetricKeySchemes.allowed,
      )
      _ <- checkOverride(
        "required-hash-algorithms",
        requiredHashAlgorithms,
        allowed.hashAlgorithms.allowed,
        defaults.hashAlgorithms.allowed,
      )
      _ <- checkOverride(
        "required-crypto-key-formats",
        requiredCryptoKeyFormats,
        cryptoConfig.provider.supportedCryptoKeyFormats,
        cryptoConfig.provider.supportedCryptoKeyFormats,
      )
      _ <- checkOverride(
        "required-signature-formats",
        requiredSignatureFormats,
        cryptoConfig.provider.supportedSignatureFormats,
        cryptoConfig.provider.supportedSignatureFormats,
      )
      _ <- signingAlgorithms
        .find(!_.supportedSigningKeySpecs.exists(signingKeys.contains))
        .map(algorithm =>
          s"Signing algorithm $algorithm supports none of the required-signing-key-specs ${show(signingKeys)}"
        )
        .toLeft(())
      _ <- encryptionAlgorithms
        .find(!_.supportedEncryptionKeySpecs.exists(encryptionKeys.contains))
        .map(algorithm =>
          s"Encryption algorithm $algorithm supports none of the required-encryption-key-specs ${show(encryptionKeys)}"
        )
        .toLeft(())
    } yield ()

  /** The effective required set: the override if it only contains allowed schemes, or the default. */
  private def checkOverride[S](
      field: String,
      configured: Option[NonEmpty[Set[S]]],
      allowed: NonEmpty[Set[S]],
      default: NonEmpty[Set[S]],
  ): Either[String, NonEmpty[Set[S]]] =
    configured match {
      case None => Right(default)
      case Some(required) =>
        val unsupported = required.filterNot(allowed.contains)
        Either.cond(
          unsupported.isEmpty,
          required,
          s"$field contains ${show(unsupported)}, which the crypto provider does not allow (allowed: ${show(allowed)})",
        )
    }

  private def show(values: Iterable[?]): String = values.map(_.toString).toSeq.sorted.mkString(", ")
}
