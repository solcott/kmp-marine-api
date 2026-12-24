package io.github.solcott.marineapi.ais

import io.github.solcott.marineapi.nmea.Sentence
import io.github.solcott.marineapi.nmea.sentence.AisSentence
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.mapNotNull

/**
 * Reassembles the AIS sentences in this flow and decodes them.
 *
 * ```
 * source.nmeaSentences()
 *   .aisMessages()
 *   .messages()
 *   .filterIsInstance<AisPositionReport>()
 *   .collect { target -> plot(target.mmsi, target.position) }
 * ```
 *
 * Non-AIS sentences pass straight through and are ignored, so this composes with the rest of a feed
 * rather than needing one of its own -- a receiver interleaves `!AIVDM` with its own `$GPGGA`.
 *
 * **A multi-sentence message is held until it is complete.** A type 5 static report is 424 bits and
 * always arrives as two sentences; a type 21 with a long name can take three. Other messages may
 * arrive in between and are emitted as they do, so a long message can come out after a short one
 * that began later.
 *
 * Several incomplete sequences are held at once, told apart by radio channel and message id. A
 * receiver that leaves the channel empty can still be followed by the id. One that leaves the id
 * empty can be followed by the channel, but only until something else is heard on that channel.
 * Fragments whose ids or channels differ are never joined, nor are those either side of a missing
 * one.
 *
 * A sequence that never completes -- because a fragment was lost to interference, which happens
 * constantly on a busy waterway -- is discarded rather than being decoded from the pieces that did
 * arrive. That happens when its id is used again, or once more than eight AIS sentences have passed
 * without adding to it, which also bounds how much is held. Anything held when the flow ends is
 * dropped: an incomplete message is not a message.
 *
 * @param registry which message types to decode; the rest arrive as [AisResult.Unsupported]
 */
public fun Flow<Sentence>.aisMessages(
  registry: AisRegistry = AisRegistry.Default,
): Flow<AisResult> = flow {
  val assembler = FragmentAssembler()
  collect { sentence ->
    if (sentence !is AisSentence) return@collect
    assembler.add(sentence)?.let { emit(registry.decode(joinFragments(it))) }
  }
}

/** Drops the payloads that did not decode, leaving the messages. */
public fun Flow<AisResult>.messages(): Flow<AisMessage> = mapNotNull { it.messageOrNull() }

/**
 * Decodes this sentence on its own, or `null` if it is one fragment of a longer message.
 *
 * For a caller holding a single sentence rather than a flow. A fragmented message needs the
 * sentences around it, which only [aisMessages] has.
 */
public fun AisSentence.aisMessageOrNull(registry: AisRegistry = AisRegistry.Default): AisResult? =
  if (isFragmented) null else registry.decode(Sixbit(payload, fillBits))
