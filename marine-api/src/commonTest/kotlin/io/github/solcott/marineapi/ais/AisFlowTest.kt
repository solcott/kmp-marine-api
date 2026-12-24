package io.github.solcott.marineapi.ais

import io.github.solcott.marineapi.nmea.Checksum
import io.github.solcott.marineapi.nmea.ParseResult
import io.github.solcott.marineapi.nmea.Sentence
import io.github.solcott.marineapi.nmea.SentenceRegistry
import io.github.solcott.marineapi.nmea.sentence.Vdm
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest

/** A two-sentence type 5 static report, and a single-sentence type 1, from the Java suite. */
private object Sentences {
  const val POSITION = "!AIVDM,1,1,,B,177KQJ5000G?tO`K>RA1wUbN0TKH,0*5C"
  const val STATIC_1 =
    "!AIVDM,2,1,1,A,55?MbV02;H;s<HtKR20EHE:0@T4@Dn2222222216L961O5Gf0NSQEp6ClRp8,0*1C"
  const val STATIC_2 = "!AIVDM,2,2,1,A,88888888880,2*25"
  const val GGA = "\$GPGGA,120044.567,6011.552,N,02501.941,E,1,00,2.0,28.0,M,19.6,M,,*63"
}

/**
 * A second type 5, from another vessel, for the tests that need two sequences in the air at once.
 */
private const val OTHER_1 = "53aDpaT000010;CKKB0h4Q8TpLDr222222222216<P:656rd07Tai0CKk5hD"
private const val OTHER_2 = "Q1C`8888880"
private const val POSITION_MMSI = 477_553_000
private const val OTHER_MMSI = 244_660_390
private const val OTHER_DESTINATION = "R'DAM/LWARDEN"

/** One fragment of a message, with the envelope under the test's control. */
private fun fragment(
  number: Int,
  id: String = "",
  channel: String = "",
  payload: String,
  of: Int = 2,
  type: String = "AIVDM",
): String {
  val fillBits = if (number == of) 2 else 0
  return Checksum.append("!$type,$of,$number,$id,$channel,$payload,$fillBits")
}

private fun sentencesOf(vararg lines: String): Flow<Sentence> = flow {
  for (line in lines) {
    val result = SentenceRegistry.Default.parse(line)
    emit(assertIs<ParseResult.Ok>(result, "fixture did not parse: $result").sentence)
  }
}

/** The senders of the messages decoded from [lines], in the order they came out. */
private suspend fun mmsisOf(vararg lines: String): List<Int> =
  sentencesOf(*lines).aisMessages().messages().toList().map { it.mmsi }

class AisFlowTest {

  @Test
  fun decodesASingleSentenceMessage() = runTest {
    val results = sentencesOf(Sentences.POSITION).aisMessages().toList()
    val message = assertIs<AisResult.Ok>(results.single()).message
    assertIs<AisPositionReport>(message)
    assertEquals(1, message.messageType)
  }

  @Test
  fun joinsTheTwoSentencesOfAStaticReport() = runTest {
    // 424 bits will not fit in one sentence, so a type 5 always arrives split. Neither half is a
    // message on its own: the name is in the first fragment and the destination in the second, so
    // reading both proves the two were actually joined rather than decoded separately.
    val results =
      sentencesOf(Sentences.STATIC_1, Sentences.STATIC_2).aisMessages().messages().toList()
    val report = assertIs<AisStaticAndVoyageData>(results.single())
    assertEquals("EVER DIADEM", report.name)
    assertEquals(351_759_000, report.mmsi)
    assertEquals("NEW YORK", report.destination, "which only the second fragment carries")
  }

  @Test
  fun emitsNothingUntilTheLastFragmentArrives() = runTest {
    assertEquals(emptyList(), sentencesOf(Sentences.STATIC_1).aisMessages().toList())
  }

  @Test
  fun takesTheFillBitsFromTheLastFragmentOnly() = runTest {
    // Only the final fragment can end mid-character; the others are whole by construction. The
    // second sentence here declares 2 fill bits and the first declares 0.
    val results = sentencesOf(Sentences.STATIC_1, Sentences.STATIC_2).aisMessages().toList()
    val payload = assertIs<AisResult.Ok>(results.single()).payload
    assertEquals(2, payload.fillBits)
    assertEquals(424, payload.size, "which is exactly the length of a type 5")
  }

  @Test
  fun ignoresSentencesThatAreNotAis() = runTest {
    // AIS arrives interleaved with the receiver's own NMEA, so this has to compose with the rest
    // of a feed rather than needing one of its own.
    val results =
      sentencesOf(Sentences.GGA, Sentences.POSITION, Sentences.GGA).aisMessages().toList()
    assertEquals(1, results.size)
  }

  @Test
  fun keepsASequenceThatASingleSentenceMessageArrivesWithin() = runTest {
    // The position report is on the other channel, so it says nothing about whether the rest of the
    // static report is coming. gpsd holds a context per channel and decodes both.
    val results =
      sentencesOf(Sentences.STATIC_1, Sentences.POSITION, Sentences.STATIC_2)
        .aisMessages()
        .messages()
        .toList()
    assertEquals(2, results.size)
    assertIs<AisPositionReport>(results[0], "emitted as it arrives, not held behind the sequence")
    assertEquals("NEW YORK", assertIs<AisStaticAndVoyageData>(results[1]).destination)
  }

  @Test
  fun keepsInterleavedSequencesOnTheTwoChannelsApart() = runTest {
    // The same message id on both, which each channel is free to use, so only the channel tells
    // them apart.
    val results =
      sentencesOf(
          Sentences.STATIC_1,
          fragment(1, id = "1", channel = "B", payload = OTHER_1),
          Sentences.STATIC_2,
          fragment(2, id = "1", channel = "B", payload = OTHER_2),
        )
        .aisMessages()
        .messages()
        .toList()
    assertEquals(listOf(351_759_000, OTHER_MMSI), results.map { it.mmsi })
    assertEquals(
      listOf("NEW YORK", OTHER_DESTINATION),
      results.map { assertIs<AisStaticAndVoyageData>(it).destination },
    )
  }

  @Test
  fun keepsInterleavedSequencesOnOneChannelApartByMessageId() = runTest {
    // One radio cannot hear this, but a feed merged from two receivers carries it.
    val results =
      mmsisOf(
        Sentences.STATIC_1,
        fragment(1, id = "2", channel = "A", payload = OTHER_1),
        Sentences.STATIC_2,
        fragment(2, id = "2", channel = "A", payload = OTHER_2),
      )
    assertEquals(listOf(351_759_000, OTHER_MMSI), results)
  }

  @Test
  fun followsAReceiverThatLeavesTheMessageIdEmpty() = runTest {
    val first = fragment(1, channel = "B", payload = OTHER_1)
    val second = fragment(2, channel = "B", payload = OTHER_2)
    assertEquals(
      listOf(351_759_000, OTHER_MMSI),
      mmsisOf(Sentences.STATIC_1, first, Sentences.STATIC_2, second),
    )
    // The position report is on B too. With no id, what follows it could be the end of any message.
    assertEquals(listOf(POSITION_MMSI), mmsisOf(first, Sentences.POSITION, second))
  }

  @Test
  fun followsAReceiverThatLeavesTheChannelEmpty() = runTest {
    val first = fragment(1, id = "2", payload = OTHER_1)
    val second = fragment(2, id = "2", payload = OTHER_2)
    assertEquals(
      listOf(POSITION_MMSI, OTHER_MMSI),
      mmsisOf(first, Sentences.POSITION, second),
    )
  }

  @Test
  fun followsAReceiverThatLeavesBothEmptyOnlyWhileFragmentsAreAdjacent() = runTest {
    val first = fragment(1, payload = OTHER_1)
    val second = fragment(2, payload = OTHER_2)
    assertEquals(listOf(OTHER_MMSI), mmsisOf(first, second))
    assertEquals(listOf(POSITION_MMSI), mmsisOf(first, Sentences.POSITION, second))
  }

  @Test
  fun neverJoinsFragmentsThatDisagreeOnAnIdentifier() = runTest {
    // Each is the end of some other message whose beginning was lost.
    val otherId = fragment(2, id = "4", channel = "A", payload = OTHER_2)
    val otherChannel = fragment(2, id = "1", channel = "B", payload = OTHER_2)
    val ownVessel = fragment(2, id = "1", channel = "A", payload = OTHER_2, type = "AIVDO")
    for (stray in listOf(otherId, otherChannel, ownVessel)) {
      assertEquals(emptyList(), mmsisOf(Sentences.STATIC_1, stray), stray)
    }
  }

  @Test
  fun joinsNothingWhenAFragmentCouldBelongToEitherSequence() = runTest {
    val onB = fragment(1, id = "1", channel = "B", payload = OTHER_1)
    val noChannel = fragment(2, id = "1", payload = OTHER_2)
    assertEquals(emptyList(), mmsisOf(Sentences.STATIC_1, onB, noChannel))
  }

  @Test
  fun discardsASequenceMissingItsMiddle() = runTest {
    // The last fragment matches on channel, id and count, so only the numbering shows the hole.
    val results =
      sentencesOf(
          fragment(1, id = "1", channel = "A", payload = OTHER_1, of = 3),
          fragment(3, id = "1", channel = "A", payload = OTHER_2, of = 3),
        )
        .aisMessages()
        .toList()
    assertEquals(emptyList(), results)
  }

  @Test
  fun replacesASequenceWhoseIdIsUsedAgain() = runTest {
    // The ending of the first was lost, and its beginning must not be given the second's.
    val results =
      mmsisOf(
        Sentences.STATIC_1,
        fragment(1, id = "1", channel = "A", payload = OTHER_1),
        fragment(2, id = "1", channel = "A", payload = OTHER_2),
      )
    assertEquals(listOf(OTHER_MMSI), results)
  }

  @Test
  fun givesUpOnASequenceAfterTooManyOtherSentences() = runTest {
    fun feed(intervening: Int) =
      arrayOf(Sentences.STATIC_1, *Array(intervening) { Sentences.POSITION }, Sentences.STATIC_2)
    assertTrue(351_759_000 in mmsisOf(*feed(MAX_INTERVENING_SENTENCES)))
    assertTrue(351_759_000 !in mmsisOf(*feed(MAX_INTERVENING_SENTENCES + 1)))
  }

  @Test
  fun discardsASequenceThatNeverEnds() = runTest {
    // Held state is bounded: a first fragment that is never followed is dropped when its
    // id is used again, and anything still held when the feed ends is dropped with it.
    val results =
      sentencesOf(Sentences.STATIC_1, Sentences.STATIC_1, Sentences.STATIC_1).aisMessages().toList()
    assertEquals(emptyList(), results)
  }

  @Test
  fun ignoresAContinuationWithNoBeginning() = runTest {
    // A feed joined partway through starts with the middle of a message. There is nothing to
    // attach it to, so it is skipped rather than decoded as though it were a whole one.
    assertEquals(emptyList(), sentencesOf(Sentences.STATIC_2).aisMessages().toList())
  }

  @Test
  fun narrowsToOneMessageTypeWithoutReflection() = runTest {
    // What replaces AbstractAISMessageListener and its GenericTypeResolver.
    val feed =
      sentencesOf(Sentences.POSITION, Sentences.STATIC_1, Sentences.STATIC_2, Sentences.POSITION)
    val positions = feed.aisMessages().messages().filterIsInstance<AisPositionReport>().toList()
    assertEquals(2, positions.size)
    assertTrue(positions.all { it.position != null })
  }

  @Test
  fun reportsAnUnsupportedTypeRatherThanDroppingIt() = runTest {
    // A type 8 binary broadcast: not decoded, but not silently discarded either.
    val binary = Checksum.append("!AIVDM,1,1,,A,801uc0qNTPP0>PUPPP1BUPP0,0")
    val results = sentencesOf(binary).aisMessages().toList()
    assertEquals(8, assertIs<AisResult.Unsupported>(results.single()).messageType)
    assertEquals(emptyList(), sentencesOf(binary).aisMessages().messages().toList())
  }

  @Test
  fun decodesASingleSentenceDirectly() {
    // For a caller holding one sentence rather than a flow.
    val sentence =
      assertIs<Vdm>(
        assertIs<ParseResult.Ok>(SentenceRegistry.Default.parse(Sentences.POSITION)).sentence,
      )
    assertIs<AisPositionReport>(assertIs<AisResult.Ok>(sentence.aisMessageOrNull()).message)

    val fragment =
      assertIs<Vdm>(
        assertIs<ParseResult.Ok>(SentenceRegistry.Default.parse(Sentences.STATIC_1)).sentence,
      )
    assertNull(fragment.aisMessageOrNull(), "one fragment of a message is not a message")
  }
}
