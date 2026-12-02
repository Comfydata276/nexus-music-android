package org.medianexus.music.downloads

import android.app.job.JobScheduler
import android.content.Context
import android.net.NetworkCapabilities
import android.os.Looper
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

/** What is asked of Android's job scheduler to carry downloads on, on Android's own classes. */
@RunWith(RobolectricTestRunner::class)
class KeeperTest {
    private lateinit var context: Context
    private lateinit var jobs: JobScheduler

    @Before
    fun start() {
        context = RuntimeEnvironment.getApplication()
        jobs = context.getSystemService(JobScheduler::class.java)
        DownloadKeeper.visible = false
        DownloadKeeper.letGo(context)
    }

    @After
    fun stop() = DownloadKeeper.letGo(context)

    @Test
    fun theJobAsksForANetworkByWhatItIsNotByWhetherAndroidHasValidatedIt() {
        val any = DownloadKeeper.job(context, wifiOnly = false, userInitiated = false).requiredNetwork!!
        assertTrue(any.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        // A home Wi-Fi with a server on it and no internet beyond is never "validated".
        assertFalse(any.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        assertFalse(any.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        // A server reached over a VPN is as good as any.
        assertFalse(any.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
        val wifi = DownloadKeeper.job(context, wifiOnly = true, userInitiated = false).requiredNetwork!!
        assertTrue(wifi.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertFalse(wifi.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
        assertTrue(DownloadKeeper.job(context, wifiOnly = true, userInitiated = false).isPersisted)
    }

    @Test
    fun aScheduleAndroidRejectedIsAskedForAgainUsingTheReplacementAccountsNetworkRule() {
        shadowOf(jobs).failOnJob(DownloadKeeper.JOB_ID)
        var current = true to true
        DownloadKeeper.update(context, busy = true, wifiOnly = true) { current }
        assertNull(jobs.getPendingJob(DownloadKeeper.JOB_ID))
        // The outgoing account used Wi-Fi only. The replacement uses any network and has
        // work, but has not driven a keeper publication by the time the old retry is due.
        current = true to false
        allowSchedulingAgain()
        shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS)
        val retried = jobs.getPendingJob(DownloadKeeper.JOB_ID)
        assertNotNull(retried)
        assertFalse(retried!!.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }

    @Test
    fun theRejectedScheduleIsNotRetriedForAClosedAccount() {
        shadowOf(jobs).failOnJob(DownloadKeeper.JOB_ID)
        var current: Pair<Boolean, Boolean>? = true to true
        DownloadKeeper.update(context, busy = true, wifiOnly = true) { current }
        current = null
        allowSchedulingAgain()
        shadowOf(Looper.getMainLooper()).idleFor(31, TimeUnit.SECONDS)
        assertNull(jobs.getPendingJob(DownloadKeeper.JOB_ID))
    }

    private fun allowSchedulingAgain() {
        // The stand-in scheduler has no public way to undo a rejection.
        shadowOf(jobs).let { shadow ->
            val failures = shadow.javaClass.getDeclaredField("jobsToFail").apply { isAccessible = true }
            (failures.get(shadow) as MutableCollection<*>).clear()
        }
    }

    @Test
    fun signedOutTheJobIsLetGoAndAChangeOfNetworkRuleAsksAfresh() {
        DownloadKeeper.update(context, busy = true, wifiOnly = true)
        val first = jobs.getPendingJob(DownloadKeeper.JOB_ID)!!
        assertTrue(first.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        // Wi-Fi only switched off: the job is asked for again, for any network.
        DownloadKeeper.update(context, busy = true, wifiOnly = false)
        assertFalse(jobs.getPendingJob(DownloadKeeper.JOB_ID)!!.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        // Signed out: nothing is carried on.
        DownloadKeeper.letGo(context)
        assertNull(jobs.getPendingJob(DownloadKeeper.JOB_ID))
        assertEquals(0, jobs.allPendingJobs.size)
    }
}
