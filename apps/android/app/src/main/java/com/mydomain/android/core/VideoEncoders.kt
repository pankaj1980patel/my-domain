package com.mydomain.android.core

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log

/**
 * Which H.264 encoder to open. Android's default for the type can be the
 * software one even where the chip has its own (on the TV,
 * `c2.android.avc.encoder` is listed first: 19 frames a second at 720p
 * against the hardware's 31), so it is picked by name: hardware first,
 * software after, each tried until one configures.
 */
object VideoEncoders {
    private const val TAG = "mydomain_encoder"
    private const val AVC = "video/avc"

    /** What a device's encoder says about one size and rate. */
    data class Candidate(val name: String, val hardware: Boolean, val size: Boolean, val rate: Boolean)

    /** Android's own software encoders, whatever a device claims. */
    fun isSoftwareName(name: String): Boolean =
        name.startsWith("c2.android.", true) || name.startsWith("OMX.google.", true)

    /**
     * The names to try, best first: those that can do the size, hardware
     * before software; among equals, one that also claims the rate. A
     * hardware encoder short of the rate still beats software, which is
     * slower at any size.
     */
    fun order(candidates: List<Candidate>): List<String> = candidates
        .filter { it.size }
        .sortedByDescending { (if (it.hardware) 2 else 0) + (if (it.rate) 1 else 0) }
        .map { it.name }

    /** The device's H.264 encoders that take a [w] x [h] picture, best first. */
    fun names(w: Int, h: Int, fps: Int): List<String> = runCatching {
        order(infos().map { info ->
            val v = info.getCapabilitiesForType(AVC).videoCapabilities
            val hw = !isSoftwareName(info.name) &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || info.isHardwareAccelerated)
            val size = v.isSizeSupported(w, h)
            Candidate(info.name, hw, size, size && v.areSizeAndRateSupported(w, h, fps.toDouble()))
        })
    }.onFailure { Log.w(TAG, "can't list encoders: $it") }.getOrDefault(emptyList())

    private fun infos(): List<MediaCodecInfo> = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { c -> c.isEncoder && c.supportedTypes.any { it.equals(AVC, true) } }
}
