package minty.emanata.meta

import minty.emanata.data.ReadingDirection
import minty.emanata.meta.BookMetadata.Direction
import minty.emanata.meta.BookMetadata.From
import minty.emanata.meta.EmbedAnswers.Answer
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Embed dialog's answers make confirmed, vetted values. */
class EmbedAnswersTest {
    private val best = BookMetadata(Direction(ReadingDirection.RTL, From.DETECTED), cover = "3.jpg", alone = setOf("1.jpg"), pairedWithNext = setOf("4.jpg"), firstAlone = false, firstShown = "2.jpg")

    @Test
    fun aDirectionLeftAsOfferedIsVettedWhereItCameFrom() {
        val confirmed = EmbedAnswers.confirmed(best, Answer(ReadingDirection.RTL, changed = false))
        assertEquals(best.copy(direction = Direction(ReadingDirection.RTL, From.DETECTED, vetted = true)), confirmed)
    }

    @Test
    fun aDirectionPickedIsTheBooksOwn() {
        val confirmed = EmbedAnswers.confirmed(best, Answer(ReadingDirection.LTR, changed = true))
        assertEquals(Direction(ReadingDirection.LTR, From.BOOK, vetted = true), confirmed.direction)
        assertEquals(null, EmbedAnswers.confirmed(best, Answer(null, changed = true)).direction)
    }

    @Test
    fun theCoverAndSpreadsGoOnlyWhenKept() {
        val confirmed = EmbedAnswers.confirmed(best, Answer(ReadingDirection.RTL, changed = false, cover = false, spreads = false))
        assertEquals(BookMetadata(Direction(ReadingDirection.RTL, From.DETECTED, vetted = true)), confirmed)
    }

    @Test
    fun theRestKeepTheirOwnDirectionUnlessOneWasPicked() {
        val other = BookMetadata(Direction(ReadingDirection.LTR, From.FOLDER, vetted = true))
        assertEquals(ReadingDirection.LTR, EmbedAnswers.confirmed(other, Answer(ReadingDirection.RTL, changed = false)).direction?.dir)
        assertEquals(ReadingDirection.TTB, EmbedAnswers.confirmed(other, Answer(ReadingDirection.TTB, changed = true)).direction?.dir)
    }

    @Test
    fun anUnseenDirectionLeftAsOfferedIsVettedOnlyAsItWas() {
        val unseen = EmbedAnswers.confirmed(best, Answer(null, changed = false), seen = false)
        assertEquals(Direction(ReadingDirection.RTL, From.DETECTED, vetted = false), unseen.direction)
        val picked = EmbedAnswers.confirmed(best, Answer(ReadingDirection.LTR, changed = true), seen = false)
        assertEquals(Direction(ReadingDirection.LTR, From.BOOK, vetted = true), picked.direction)
    }
}
