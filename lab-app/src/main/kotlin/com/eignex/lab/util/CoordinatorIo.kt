package com.eignex.lab.util

import kotlinx.coroutines.Dispatchers

/** Separate elastic IO views keep uploads, fsync, signing and Nomad RPCs from starving heartbeats and claims. */
internal object CoordinatorIo {
    val control = Dispatchers.IO.limitedParallelism(16)
    /** Registration calls Nomad synchronously; isolate it from /renew and /claim heartbeats. */
    val register = Dispatchers.IO.limitedParallelism(8)
    /** Short-lived GCS/S3 URL signing must never queue behind bulk input downloads or Gradle cache writes. */
    val signing = Dispatchers.IO.limitedParallelism(16)
    val artifacts = Dispatchers.IO.limitedParallelism(12)
    // Bounded small commits must not wait behind multi-megabyte input streams.
    val results = Dispatchers.IO.limitedParallelism(8)
    val packedResults = Dispatchers.IO.limitedParallelism(4)
    val capacity = Dispatchers.IO.limitedParallelism(4)
}
