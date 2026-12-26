package com.dataproxy.network

/** Which network outbound traffic leaves on. [key] is what gets persisted. */
enum class NetworkMode(val key: String) {
    CELLULAR("cellular"),
    WIFI("wifi"),
    AUTO("auto");

    companion object {
        /** Anything unknown or missing falls back to cellular, the app's purpose. */
        fun fromKey(key: String?): NetworkMode =
            entries.firstOrNull { it.key == key } ?: CELLULAR
    }
}
