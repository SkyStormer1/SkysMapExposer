package com.skystormer.skysmapexposer.download

/** A region of a terrain file that could not be read: skipped and named at the end ([SkippedRegions.UNREADABLE]). */
class UnreadableRegion(cause: Throwable) : Exception(cause)
