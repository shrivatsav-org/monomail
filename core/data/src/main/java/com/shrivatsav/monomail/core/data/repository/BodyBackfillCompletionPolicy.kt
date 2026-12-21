package com.shrivatsav.monomail.core.data.repository

internal fun shouldNotifyBodyBackfillCompletion(
    userInitiated: Boolean,
    finished: Boolean,
    successful: Boolean,
    total: Int
): Boolean = userInitiated && finished && successful && total > 0
