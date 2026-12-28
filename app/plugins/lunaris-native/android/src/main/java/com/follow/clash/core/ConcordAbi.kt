package com.follow.clash.core

// Callbacks invoked by the small Lunaris JNI adapter to Concord's mobile C ABI.
interface FrameReceiver {
    fun onFrame(frame: ByteArray): Boolean
    fun onClosed()
}

interface PlatformHost {
    fun protect(fd: Int): Boolean
    fun resolveUid(protocol: Int, source: String, target: String): Int
    fun resolvePackage(uid: Int): String
}
