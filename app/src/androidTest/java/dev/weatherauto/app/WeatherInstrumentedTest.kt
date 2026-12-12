package dev.weatherauto.app

import android.Manifest
import android.annotation.SuppressLint
import android.os.Build
import android.view.View
import android.content.pm.ActivityInfo
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.rules.TestRule

@RunWith(AndroidJUnit4::class)
class WeatherInstrumentedTest {
    @get:Rule(order = 0)
    val notifications = TestRule { base, description ->
        if (Build.VERSION.SDK_INT >= 33) GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS).apply(base, description)
        else base
    }

    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private fun title(id: Int) = compose.activity.getString(id)

    @Test fun overviewStartsAndStopsARealServiceWithoutNetworkRequests() {
        compose.onNodeWithText(title(R.string.dashboard)).performClick()
        val start = title(R.string.start)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(start) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(start).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(title(R.string.monitor_running)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(title(R.string.stop)).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(title(R.string.monitor_off)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun navigationSurvivesRecreationAndLandscape() {
        compose.onNodeWithText(title(R.string.settings)).performClick()
        compose.onNodeWithText(title(R.string.interval)).assertIsDisplayed()
        compose.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
        compose.waitForIdle()
        compose.onNodeWithText(title(R.string.interval)).assertIsDisplayed()
        compose.activityRule.scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText(title(R.string.interval)).assertIsDisplayed()
        compose.onNodeWithText(title(R.string.journal)).performClick()
        compose.onNodeWithText(title(R.string.export)).assertIsDisplayed()
        compose.onNodeWithText(title(R.string.browser)).performClick()
        compose.onNodeWithText(title(R.string.auth_unknown)).assertIsDisplayed()
        compose.onNodeWithText(title(R.string.dashboard)).performClick()
    }

    @Test fun roomPrunesOldEntriesAndSettingsRestore() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, WeatherDatabase::class.java).build()
        try {
            val now = System.currentTimeMillis()
            database.journal().record(JournalEvent(time = now - RETENTION_MS - 1, kind = EventKind.START))
            database.journal().record(JournalEvent(time = now, kind = EventKind.OFFLINE, online = false))
            assertEquals(EventKind.OFFLINE, database.journal().recent(0).single().kind)
            database.journal().clear()
            assertTrue(database.journal().recent(0).isEmpty())
            Settings(context).selectScreen("JOURNAL")
            assertEquals("JOURNAL", Settings(context).selectedScreen())
            Settings(context).selectScreen("HOME")
        } finally {
            database.close()
        }
    }

    @Test fun readOnlyPageProbeUsesRealWebViewAndLocalFixtures() {
        assertEquals("FOUND", inspect("poll.html").getString("poll"))
        assertEquals("THANKS", inspect("thanks.html").getString("poll"))
        assertEquals("ABSENT", inspect("no-poll.html").getString("poll"))
        assertEquals("CAPTCHA", inspect("captcha.html").getString("guard"))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun inspect(fixture: String): JSONObject {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val html = instrumentation.context.assets.open(fixture).bufferedReader().use { it.readText() }
        val script = instrumentation.targetContext.assets.open("page-probe.js").bufferedReader().use { it.readText() }
        val data = AtomicReference<String>()
        val complete = CountDownLatch(1)
        lateinit var browser: WebView
        instrumentation.runOnMainSync {
            browser = WebView(compose.activity)
            browser.measure(View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
            browser.layout(0, 0, 800, 600)
            browser.settings.javaScriptEnabled = true
            browser.settings.blockNetworkLoads = true
            browser.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    view.evaluateJavascript(script) { result ->
                        data.set(result)
                        complete.countDown()
                    }
                }
            }
            browser.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        }
        try {
            assertTrue("Fixture probe timed out", complete.await(10, TimeUnit.SECONDS))
            return JSONObject(data.get())
        } finally {
            instrumentation.runOnMainSync { browser.destroy() }
        }
    }
}
