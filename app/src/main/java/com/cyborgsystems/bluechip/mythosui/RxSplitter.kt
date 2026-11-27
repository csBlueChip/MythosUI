package com.cyborgsystems.bluechip.mythosui

/**
 * Splits the received byte stream into text and LCD mirror frames.
 * Frame: 0x1F 'M' len16 (LE) payload[len]; payload = rotation, x y w h (u16 LE), RGB565.
 * Text never contains 0x1F (not even inside UTF-8), and the board only sends a
 * frame between whole messages. A frame may be split across any number of chunks.
 */
class RxSplitter(
    private val onText: (ByteArray) -> Unit,
    private val onFrame: (ByteArray) -> Unit,
) {
    private var st = TEXT
    private var len = 0
    private var got = 0
    private var buf = ByteArray(0)

    @Synchronized
    fun feed(b: ByteArray) {
        var i = 0
        while (i < b.size) {
            when (st) {
                TEXT -> {
                    var j = i
                    while (j < b.size && b[j] != US) j++
                    if (j > i) onText(b.copyOfRange(i, j))
                    if (j < b.size) st = TYPE
                    i = j + 1
                }
                TYPE -> if (b[i] == 'M'.code.toByte()) { st = LEN0; i++ } else st = TEXT   // not a frame: drop 0x1F, re-read as text
                LEN0 -> { len = b[i].toInt() and 0xFF; st = LEN1; i++ }
                LEN1 -> {
                    len = len or ((b[i].toInt() and 0xFF) shl 8); i++
                    buf = ByteArray(len); got = 0
                    if (len == 0) { st = TEXT; onFrame(buf) } else st = BODY
                }
                BODY -> {
                    val n = minOf(len - got, b.size - i)
                    System.arraycopy(b, i, buf, got, n)
                    got += n; i += n
                    if (got == len) { st = TEXT; onFrame(buf) }
                }
            }
        }
    }

    /** new link: drop any half frame */
    @Synchronized
    fun reset() { st = TEXT; len = 0; got = 0; buf = ByteArray(0) }

    private companion object {
        const val US: Byte = 0x1F
        const val TEXT = 0; const val TYPE = 1; const val LEN0 = 2; const val LEN1 = 3; const val BODY = 4
    }
}
