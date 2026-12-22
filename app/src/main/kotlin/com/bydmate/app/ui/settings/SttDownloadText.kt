package com.bydmate.app.ui.settings

import com.bydmate.app.voice.AsrModelSpec

/** Offline archives at or above this size show the large-download warning before downloading. */
internal const val LARGE_DOWNLOAD_WARNING_MB = 500

/** A model whose download needs this much free space also warns (unpacking headroom). */
internal const val LARGE_DOWNLOAD_FREE_BYTES = 1024L * 1024 * 1024

/** True when [spec]'s download is large enough to deserve the warning hint when not [ready]. */
internal fun isLargeSttDownload(spec: AsrModelSpec, ready: Boolean): Boolean =
    !ready && (
        spec.sizeMb >= LARGE_DOWNLOAD_WARNING_MB || spec.requiredFreeBytes >= LARGE_DOWNLOAD_FREE_BYTES
    )
