package pt.alinha.notifications.internal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TextTest {
    @Test
    fun `a short text is kept whole`() {
        assertEquals("Rever riscos", "Rever riscos".takeWhole(200))
    }

    @Test
    fun `a long text is cut at the limit`() {
        assertEquals("abc", "abcdef".takeWhole(3))
    }

    @Test
    fun `a cut never leaves half of an emoji`() {
        val text = "ab🚀cd" // ab🚀cd

        assertEquals("ab", text.takeWhole(3))
        assertEquals("ab🚀", text.takeWhole(4))
    }

    @Test
    fun `an emoji that ends exactly at the limit is kept`() {
        assertEquals("ab🚀", "ab🚀".takeWhole(4))
    }
}
