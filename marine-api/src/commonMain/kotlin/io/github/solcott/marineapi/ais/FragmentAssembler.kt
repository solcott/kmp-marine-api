package io.github.solcott.marineapi.ais

import io.github.solcott.marineapi.nmea.sentence.AisSentence

/**
 * How many AIS sentences may pass without adding to a sequence before it is given up on.
 *
 * This is what bounds the held state, since each held sequence needed a sentence of its own to
 * start it. It also guards against joining two messages: ids are a single digit handed out in turn,
 * so the same one comes round again after nine others, and a sequence that lost its ending must be
 * gone by then or it would accept the ending of its successor.
 */
internal const val MAX_INTERVENING_SENTENCES: Int = 8

/**
 * Collects fragments into whole messages, holding several incomplete sequences at once.
 *
 * gpsd holds one per radio channel and ignores the message id. This uses the id as well, so that a
 * feed merged from several receivers, where one channel's messages do interleave, can be followed.
 *
 * Losing a message is preferred to inventing one throughout: wherever it is unclear which sequence
 * a fragment belongs to, it is joined to none.
 */
internal class FragmentAssembler {
  private val held = mutableListOf<FragmentSequence>()

  /** Takes the next AIS sentence, returning every fragment of the message it completes, if any. */
  fun add(sentence: AisSentence): List<AisSentence>? {
    val continued = held.filter { it.isContinuedBy(sentence) }.singleOrNull()
    held.removeAll { it !== continued && it.isEndedBy(sentence) }

    if (continued != null) {
      continued.append(sentence)
      if (!sentence.isLastFragment) return null
      held.remove(continued)
      return continued.fragments
    }

    if (!sentence.isFragmented) return listOf(sentence)
    if (sentence.isFirstFragment) held += FragmentSequence(sentence)
    return null
  }

  private class FragmentSequence(first: AisSentence) {
    val fragments = mutableListOf(first)
    private var messageId = first.messageId
    private var radioChannel = first.radioChannel

    /** AIS sentences seen since the last fragment. */
    private var intervening = 0

    /** Whether any of those could have been on this sequence's channel. */
    private var isInterrupted = false

    fun append(fragment: AisSentence) {
      fragments += fragment
      messageId = messageId ?: fragment.messageId
      radioChannel = radioChannel ?: fragment.radioChannel
      intervening = 0
      isInterrupted = false
    }

    /**
     * Stricter than [AisSentence.continues], which accepts a neighbour that agrees on either the
     * channel or the id. With several sequences held that would join two messages, so here an
     * identifier may be missing but may not differ.
     *
     * Without an id on both sides the channel is the only evidence, and it only identifies a
     * fragment while nothing else has been heard on it.
     */
    fun isContinuedBy(sentence: AisSentence): Boolean {
      val last = fragments.last()
      return sentence.fragmentCount == last.fragmentCount &&
        sentence.fragmentNumber == last.fragmentNumber + 1 &&
        sharesStreamWith(sentence) &&
        if (messageId == null || sentence.messageId == null) !isInterrupted
        else messageId == sentence.messageId
    }

    /** Records a sentence that is not part of this sequence, and whether that finishes it off. */
    fun isEndedBy(sentence: AisSentence): Boolean {
      intervening++
      if (intervening > MAX_INTERVENING_SENTENCES) return true
      if (!sharesStreamWith(sentence)) return false
      isInterrupted = true
      // With no id, nothing could now show that a later fragment belongs here. With one, the only
      // thing that ends it is the id being used again, by a fragment that does not follow on.
      return messageId == null || (sentence.isFragmented && sentence.messageId == messageId)
    }

    /** Whether [sentence] is from the same source and could be on the same channel. */
    private fun sharesStreamWith(sentence: AisSentence): Boolean {
      val first = fragments.first()
      return sentence.talker == first.talker &&
        sentence.id == first.id &&
        (radioChannel == null ||
          sentence.radioChannel == null ||
          radioChannel == sentence.radioChannel)
    }
  }
}
