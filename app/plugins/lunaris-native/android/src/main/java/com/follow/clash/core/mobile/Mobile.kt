package com.follow.clash.core.mobile

import com.follow.clash.core.FrameReceiver
import com.follow.clash.core.PlatformHost

/** Local, source-built JNI adapter to the pinned Concord C ABI; no implicit library load. */
internal object Mobile {
    @JvmStatic external fun loadVerifiedFd(fd: Int): Boolean
    @JvmStatic external fun openSession(receiver: FrameReceiver): Long
    @JvmStatic external fun sendFrame(session: Long, frame: ByteArray): Boolean
    @JvmStatic external fun closeSession(session: Long)
    @JvmStatic external fun setPlatformHost(host: PlatformHost?)
    @JvmStatic external fun adoptFd(fd: Int): Long
}
