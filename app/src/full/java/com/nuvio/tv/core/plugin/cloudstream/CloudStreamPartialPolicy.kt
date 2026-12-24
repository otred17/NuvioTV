package com.nuvio.tv.core.plugin.cloudstream

/** Publish early links immediately, then bounded cumulative snapshots. */
internal fun shouldPublishCloudStreamPartial(count: Int): Boolean =
    count in 1..3 || (count > 3 && count % 8 == 0)
