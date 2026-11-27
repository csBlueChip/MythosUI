package com.cyborgsystems.bluechip.mythosui

/** A byte-stream connection to the board (USB serial or BLE UART). */
interface Link {
    /** true while the link is open and can send */
    val up: Boolean

    fun write(b: ByteArray)

    /** user disconnect: stop, no reconnect; reports state "idle" */
    fun close()

    interface Listener {
        /** state: "connecting" | "connected" | "lost" (reconnecting / waiting) | "idle" */
        fun onState(state: String, info: String)
        fun onData(b: ByteArray)
        fun onError(msg: String)
        fun onDevice(addr: String, name: String, rssi: Int, uart: Boolean) {}
        fun onScan(on: Boolean) {}
    }
}
