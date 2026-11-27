package com.cyborgsystems.bluechip.mythosui

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * Streaming UTF-8 decoder: a character split across USB reads or BLE
 * notifications is kept until its last byte arrives. Invalid bytes become U+FFFD.
 */
class Utf8Stream {
    private val dec = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var rest = ByteArray(0)         // incomplete sequence from the last chunk (max 3 bytes)

    @Synchronized
    fun decode(b: ByteArray): String {
        val inb = ByteBuffer.wrap(if (rest.isEmpty()) b else rest + b)
        val out = CharBuffer.allocate(inb.remaining() + 2)
        dec.decode(inb, out, false)          // false: an incomplete tail stays in inb
        rest = ByteArray(inb.remaining()).also { inb.get(it) }
        out.flip()
        return out.toString()
    }

    @Synchronized
    fun reset() { dec.reset(); rest = ByteArray(0) }
}
