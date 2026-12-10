package com.example.ggswidget

import android.app.ForegroundServiceStartNotAllowedException
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ServiceStartupTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before
    fun stopConnection() {
        WalltakerWebSocketService.stop(context)
        val deadline = SystemClock.elapsedRealtime() + 5_000
        while (WalltakerWebSocketService.refreshIfRunning() &&
            SystemClock.elapsedRealtime() < deadline
        ) {
            SystemClock.sleep(50)
        }
        assertFalse("Connection must be stopped before this test", WalltakerWebSocketService.refreshIfRunning())
    }

    @After
    fun cleanUp() {
        WalltakerWebSocketService.stop(context)
    }

    @Test
    fun routineWidgetCallbacksDoNotLaunchAStoppedService() {
        var starts = 0
        val recordingContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                starts++
                throw ForegroundServiceStartNotAllowedException("Background start denied by test")
            }
        }
        instrumentation.runOnMainSync {
            val provider = ImageWidget()
            provider.onReceive(recordingContext, Intent(AppWidgetManager.ACTION_APPWIDGET_ENABLED))
            provider.onUpdate(recordingContext, AppWidgetManager.getInstance(context), intArrayOf())
            provider.onDeleted(recordingContext, intArrayOf(-12345))
            provider.onReceive(recordingContext, Intent(ImageWidget.ACTION_UPDATE_WIDGET))
        }
        org.junit.Assert.assertEquals("Routine callbacks must not request a service start", 0, starts)
        assertFalse(WalltakerWebSocketService.refreshIfRunning())
    }

    @Test
    fun deniedForegroundStartReturnsFalseInsteadOfCrashing() {
        var attempted = false
        val deniedContext = object : ContextWrapper(context) {
            override fun startForegroundService(service: Intent): ComponentName? {
                attempted = true
                throw ForegroundServiceStartNotAllowedException("Background start denied by test")
            }
        }
        assertFalse(WalltakerWebSocketService.start(deniedContext, forceReconnect = true))
        org.junit.Assert.assertTrue("The denial path must actually execute", attempted)
        assertFalse(WalltakerWebSocketService.refreshIfRunning())
    }
}
