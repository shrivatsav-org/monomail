package com.shrivatsav.monomail.core.data.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BodyBackfillCompletionPolicyTest {
    @Test
    fun backgroundSweepNeverPostsCompletionEvenWhenSuccessful() {
        assertFalse(shouldNotifyBodyBackfillCompletion(false, true, true, 30))
    }

    @Test
    fun userRequestedSuccessfulDownloadPostsCompletion() {
        assertTrue(shouldNotifyBodyBackfillCompletion(true, true, true, 30))
    }

    @Test
    fun emptyFailedOrCancelledDownloadsNeverPostCompletion() {
        assertFalse(shouldNotifyBodyBackfillCompletion(true, true, true, 0))
        assertFalse(shouldNotifyBodyBackfillCompletion(true, true, false, 30))
        assertFalse(shouldNotifyBodyBackfillCompletion(true, false, true, 30))
    }
}
