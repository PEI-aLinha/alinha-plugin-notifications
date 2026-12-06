package pt.alinha.notifications.internal

/**
 * At most [max] UTF-16 units of this text, without cutting a character in half: `take` alone can split a surrogate
 * pair (an emoji in a task title) and leave half a character behind.
 */
internal fun String.takeWhole(max: Int): String {
    val cut = take(max)
    return if (cut.length < length && cut.lastOrNull()?.isHighSurrogate() == true) cut.dropLast(1) else cut
}
