package com.aaproxy.ev.protocol

import com.aaproxy.ev.Journal

/** Minimal logger bridge for AaCertStore routing events to the in-app Journal. */
internal object LowLevelEventLogger {
    fun log(
        category: String,
        tag: String,
        message: String,
        syncImmediately: Boolean = false
    ) {
        runCatching {
            Journal.log("[$category/$tag] $message")
        }
    }
}
