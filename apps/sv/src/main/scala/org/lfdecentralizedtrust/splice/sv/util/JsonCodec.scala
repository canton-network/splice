// Copyright © Splice contributors

package org.lfdecentralizedtrust.splice.sv.util

import com.digitalasset.canton.topology.{PartyId, SequencerId, SynchronizerId}
import io.circe.*
import org.lfdecentralizedtrust.splice.util.{Codec, CodecCompanion}

private[sv] object JsonCodec {

  implicit val partyDecoder: Decoder[PartyId] = codecDecoder(Codec.Party)
  implicit val partyEncoder: Encoder[PartyId] = Encoder.encodeString.contramap(_.toProtoPrimitive)
  implicit val synchronizerIdDecoder: Decoder[SynchronizerId] = codecDecoder(Codec.SynchronizerId)
  implicit val sequencerIdDecoder: Decoder[SequencerId] = codecDecoder(Codec.Sequencer)
  implicit val sequencerIdEncoder: Encoder[SequencerId] =
    Encoder.encodeString.contramap(_.toProtoPrimitive)

  def codecDecoder[Dec](codec: CodecCompanion[Dec])(implicit
      json: Decoder[codec.Enc]
  ): Decoder[Dec] =
    json.emap(codec.instance.decode)
}
