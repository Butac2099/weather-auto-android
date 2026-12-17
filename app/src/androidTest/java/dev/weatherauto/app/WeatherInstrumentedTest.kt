package dev.weatherauto.app

import android.Manifest
import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Build
import android.view.KeyEvent
import android.view.View
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import androidx.lifecycle.Lifecycle
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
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
import kotlinx.coroutines.flow.first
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
        // These tests exercise an already configured device, without system UI over the fixtures.
        runBlocking { Settings(InstrumentationRegistry.getInstrumentation().targetContext).finishSetup() }
        if (Build.VERSION.SDK_INT >= 33) GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS).apply(base, description)
        else base
    }

    @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

    private fun title(id: Int) = compose.activity.getString(id)

    @Test fun overviewStartsAndStopsARealServiceWithoutNetworkRequests() {
        compose.onNodeWithText(title(R.string.dashboard)).performClick()
        val start = title(R.string.start)
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(start) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        lateinit var service: WeatherService
        compose.activityRule.scenario.onActivity {
            service = checkNotNull(it.session.service)
            service.browser.ensureView().settings.blockNetworkLoads = true
        }
        val started = System.currentTimeMillis()
        compose.onNodeWithText(start).performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(title(R.string.monitor_running)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitUntil("Immediate dispatch without waiting ten minutes", 10_000) {
            service.state.value.alarmMode == AlarmMode.IMMEDIATE || runBlocking {
                (service.application as WeatherApplication).journal.recent(started).any { it.alarmMode == AlarmMode.IMMEDIATE }
            }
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
            listOf(EventKind.CHECK, EventKind.PAGE, EventKind.PREVIOUS, EventKind.LOCATION_CLICK,
                EventKind.LOCATION_OK, EventKind.POLL_AFTER_LOCATION, EventKind.ANSWER_CLICK, EventKind.CONFIRMED,
                EventKind.PAGE, EventKind.NO_POLL).forEach {
                database.journal().record(JournalEvent(kind = it, poll = Poll.THANKS.takeIf { _ -> it == EventKind.PAGE }))
            }
            val counts = database.journal().counts(0).first()
            assertEquals(DailyCounts(checks = 1, polls = 1, previous = 1, requests = 1, located = 1,
                afterLocation = 1, sent = 1, confirmations = 1, skipped = 1), counts)
            val id = java.util.UUID.randomUUID().toString()
            assertTrue(Settings(context).reservePoll(id))
            assertFalse(Settings(context).reservePoll(id))
            Settings(context).selectScreen("JOURNAL")
            assertEquals("JOURNAL", Settings(context).selectedScreen())
            Settings(context).selectScreen("HOME")
        } finally {
            database.close()
        }
    }

    @Test fun unfinishedLoginSurvivesRotationRecreationAndTemporaryBackground() {
        val scenario = compose.activityRule.scenario
        compose.onNodeWithText(title(R.string.browser)).performClick()
        compose.waitUntil("Browser service bound", 10_000) {
            var bound = false
            scenario.onActivity { bound = it.session.service != null }
            bound
        }

        val startUrl = "https://passport.yandex.ru/auth/start"
        val loginUrl = "https://passport.yandex.ru/auth"
        lateinit var session: BrowserSession
        lateinit var service: WeatherService
        lateinit var original: WebView
        scenario.onActivity { activity ->
            session = activity.session
            service = checkNotNull(session.service)
            original = service.browser.ensureView()
            original.settings.blockNetworkLoads = true
        }

        fun evaluate(script: String): String {
            val result = AtomicReference<String>()
            val done = CountDownLatch(1)
            scenario.onActivity {
                original.evaluateJavascript(script) { value ->
                    result.set(value)
                    done.countDown()
                }
            }
            assertTrue("Login fixture did not respond", done.await(5, TimeUnit.SECONDS))
            return result.get()
        }

        val pages = mapOf(
            startUrl to "<a id='start' href='$loginUrl'>Continue</a>",
            loginUrl to "<input id='step'>",
        )
        val appClient = compose.runOnUiThread { original.webViewClient }
        val fixtureClient = object : WebViewClient() {
            override fun shouldInterceptRequest(web: WebView, request: WebResourceRequest): WebResourceResponse {
                val html = pages[request.url.toString()].orEmpty()
                return WebResourceResponse("text/html", "UTF-8", html.byteInputStream())
            }

            override fun shouldOverrideUrlLoading(web: WebView, request: WebResourceRequest) =
                appClient.shouldOverrideUrlLoading(web, request)

            override fun onPageStarted(web: WebView, url: String, favicon: Bitmap?) =
                appClient.onPageStarted(web, url, favicon)

            override fun onPageFinished(web: WebView, url: String) = appClient.onPageFinished(web, url)
        }

        fun awaitStep(url: String, element: String) {
            compose.waitUntil("Login fixture committed: $element", 10_000) {
                var ready = false
                scenario.onActivity {
                    ready = original.url == url && original.progress == 100 && !service.browser.loading
                }
                ready && evaluate("document.readyState === 'complete' && !!document.getElementById('$element')") == "true"
            }
        }

        try {
            // loadDataWithBaseURL supplies a virtual history URL. Navigate ordinary
            // URLs served from memory so Back traverses the two fixture documents.
            scenario.onActivity {
                original.webViewClient = fixtureClient
                original.loadUrl(startUrl)
            }
            awaitStep(startUrl, "start")
            scenario.onActivity { assertTrue(original.requestFocus()) }
            assertEquals("true", evaluate("document.getElementById('start').focus(); document.activeElement.id === 'start'"))
            InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
            awaitStep(loginUrl, "step")
            compose.waitUntil("Native back entry for the first login page", 10_000) {
                var ready = false
                scenario.onActivity {
                    val history = original.copyBackForwardList()
                    ready = original.canGoBack() && history.currentIndex > 0 &&
                        history.getItemAtIndex(history.currentIndex - 1).url == startUrl
                }
                ready
            }
            assertEquals("true", evaluate("""
                (() => {
                    const field = document.getElementById('step');
                    field.value = 'unfinished';
                    window.originalField = field;
                    history.replaceState({step: 2}, '', '#next');
                    return location.hash === '#next';
                })()
            """.trimIndent()))

            fun checkLogin(stage: String) {
                compose.waitUntil("Browser attached $stage", 10_000) {
                    var attached = false
                    scenario.onActivity { activity ->
                        assertSame(stage, session, activity.session)
                        assertSame(stage, service, activity.session.service)
                        assertSame(stage, original, service.browser.view)
                        attached = original.isAttachedToWindow && original.isShown
                    }
                    attached
                }
                scenario.onActivity {
                    assertTrue(stage, service.browser.manualPage)
                    assertTrue(stage, original.canGoBack())
                    val history = original.copyBackForwardList()
                    assertEquals(stage, startUrl, history.getItemAtIndex(history.currentIndex - 1).url)
                    assertEquals(stage, loginUrl, original.url?.substringBefore('#'))
                }
                assertEquals(stage, "\"#next\"", evaluate("location.hash"))
                assertEquals(stage, "2", evaluate("history.state.step"))
                assertEquals(stage, "true", evaluate("window.originalField === document.getElementById('step')"))
                assertEquals(stage, "\"unfinished\"", evaluate("document.getElementById('step').value"))
            }

            fun rotate(request: Int, expected: Int, stage: String) {
                scenario.onActivity { it.requestedOrientation = request }
                compose.waitUntil(stage, 10_000) {
                    var applied = false
                    scenario.onActivity { applied = it.resources.configuration.orientation == expected }
                    applied
                }
                checkLogin(stage)
            }

            checkLogin("before rotation")
            scenario.onActivity {
                service.openWeather()
                service.browser.refresh()
                assertFalse("A retained login must not trigger navigation", service.browser.loading)
            }
            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT, "initial portrait")
            rotate(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, Configuration.ORIENTATION_LANDSCAPE, "after landscape")
            rotate(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, Configuration.ORIENTATION_PORTRAIT, "back to portrait")
            scenario.recreate()
            checkLogin("after recreation")
            scenario.moveToState(Lifecycle.State.CREATED)
            scenario.onActivity { assertSame(original, it.session.service?.browser?.view) }
            scenario.moveToState(Lifecycle.State.RESUMED)
            checkLogin("after returning from background")
            scenario.onActivity { assertTrue(service.back()) }
            compose.waitUntil("Back returns to the first local document", 10_000) {
                evaluate("!!document.getElementById('start')") == "true"
            }
            scenario.onActivity { assertEquals(startUrl, original.url) }
        } finally {
            scenario.onActivity {
                original.webViewClient = appClient
                it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }

    @Test fun dynamicOvercastPollIgnoresWeatherChangesAndRequiresFreshThanks() = exercisePoll("auto-poll.html")

    @Test fun journalRefreshKeepsLocalPairAndRejectsStaleThanks() = exercisePoll("journal-refresh.html")

    @SuppressLint("SetJavaScriptEnabled")
    private fun exercisePoll(fixture: String) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val probe = instrumentation.targetContext.assets.open("page-probe.js").bufferedReader().use { it.readText().trim() }
        val html = instrumentation.context.assets.open(fixture).bufferedReader().use { it.readText() }
        val loaded = CountDownLatch(1)
        lateinit var web: WebView
        compose.activityRule.scenario.onActivity { activity ->
            web = WebView(activity)
            web.settings.javaScriptEnabled = true
            web.settings.blockNetworkLoads = true
            activity.addContentView(web, android.view.ViewGroup.LayoutParams(-1, -1))
            web.requestFocus()
            web.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) { loaded.countDown() }
            }
            web.loadDataWithBaseURL(WEATHER_URL, html, "text/html", "UTF-8", null)
        }
        fun evaluate(code: String): String {
            val result = AtomicReference<String>()
            val done = CountDownLatch(1)
            instrumentation.runOnMainSync {
                web.evaluateJavascript(code) {
                    result.set(it)
                    done.countDown()
                }
            }
            assertTrue(done.await(5, TimeUnit.SECONDS))
            return result.get()
        }
        fun read(name: String) = JSONObject(evaluate(probe.removeSuffix("()") + "('$name')"))
        fun action(name: String) = read(name).getString("action")
        try {
            assertTrue(loaded.await(10, TimeUnit.SECONDS))
            if (fixture == "journal-refresh.html") {
                val before = read("snapshot")
                assertEquals("FOUND", before.getString("poll"))
                assertEquals("BUTTON.c3>DIV.c0.c1.c2>DIV.c4>DIV.c5", before.getString("outline").substringBefore('|'))
                evaluate("document.querySelector('.card').hidden = true")
                assertEquals("BLOCK_MISSING", read("snapshot").getString("diagnostic"))
                evaluate("document.querySelector('.card').hidden = false; refreshCard()")
                val refreshed = read("snapshot")
                assertEquals("FOUND", refreshed.getString("poll"))
                assertEquals(1, refreshed.getInt("yesCount"))
                assertEquals(1, refreshed.getInt("noCount"))
                for ((markup, guard) in listOf(
                    "<h1>Доступ ограничен</h1>" to "RESTRICTED",
                    "<h1>Я не робот</h1>" to "CAPTCHA",
                    "<input type=password>" to "AUTH",
                )) {
                    evaluate("document.body.insertAdjacentHTML('afterbegin', '$markup')")
                    val stopped = read("auto")
                    assertEquals(guard, stopped.getString("guard"))
                    assertEquals("skipped", stopped.getString("action"))
                    evaluate("document.body.firstElementChild.remove()")
                }
                evaluate("""
                    document.querySelectorAll('.choice').forEach(button => {
                        const wrapper = document.createElement('div');
                        button.replaceWith(wrapper);
                        wrapper.append(button);
                    });
                    document.querySelector('.card').insertAdjacentHTML('beforeend', '<p>Спасибо!</p>');
                """.trimIndent())
                assertEquals("clicked", action("auto"))
                assertEquals("1", evaluate("window.clicks"))
                evaluate("document.querySelector('.row').remove()")
                assertEquals("pending", action("result"))
                return
            }
            assertEquals("ABSENT", JSONObject(evaluate(probe)).getString("poll"))
            val initial = read("snapshot")
            assertEquals("clicked", action("locate"))
            assertEquals("skipped", action("locate"))
            assertEquals("1", evaluate("window.locates"))
            evaluate("""
                document.querySelector('header span').innerText = 'Округ Северный';
                document.querySelector('.weather-now').setAttribute('aria-busy', 'true');
            """.trimIndent())
            val loading = read("snapshot")
            assertFalse(loading.getBoolean("stable"))
            assertNotEquals(initial.getString("region"), loading.getString("region"))
            assertEquals(initial.getString("forecast"), loading.getString("forecast"))
            evaluate("""
                document.querySelector('[data-testid=temperature]').innerText = '−2°';
                document.querySelector('.weather-now').removeAttribute('aria-busy');
                document.querySelector('#choices').hidden = false;
            """.trimIndent())
            val refreshed = read("snapshot")
            assertTrue(refreshed.getBoolean("stable"))
            assertNotEquals(initial.getString("forecast"), refreshed.getString("forecast"))
            assertEquals("FOUND", JSONObject(evaluate(probe)).getString("poll"))
            assertTrue(refreshed.getBoolean("eligible"))
            evaluate("document.querySelector('[data-testid=condition]').innerText = 'Снег'")
            assertEquals("clicked", action("auto"))
            assertEquals("pending", action("result"))
            assertEquals("skipped", action("auto"))
            assertEquals("1", evaluate("window.clicks"))
            evaluate("document.querySelector('section').innerHTML = '<p>Спасибо!</p>'")
            assertEquals("confirmed", action("result"))
        } finally {
            instrumentation.runOnMainSync {
                (web.parent as? android.view.ViewGroup)?.removeView(web)
                web.destroy()
            }
        }
    }

    @Test fun readOnlyPageProbeUsesRealWebViewAndLocalFixtures() {
        assertEquals("FOUND", inspect("overcast.html").getString("poll"))
        val nested = inspect("nested-poll.html")
        assertEquals("FOUND", nested.getString("poll"))
        assertEquals("complete", nested.getString("domState"))
        assertEquals(1, nested.getInt("yesCount"))
        assertEquals(1, nested.getInt("noCount"))
        assertTrue(nested.getString("yesParent").startsWith("DIV.answers"))
        assertFalse(nested.toString().contains("private-user"))
        assertFalse(nested.toString().contains("secret-value"))
        val unrelated = inspect("other-pair.html")
        assertEquals("OTHER_QUESTION_SUBSCRIPTION", unrelated.getString("rejected"))
        assertEquals("ABSENT", unrelated.getString("poll"))
        assertEquals("UNRELATED_PAIR", unrelated.getString("diagnostic"))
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
            browser.loadDataWithBaseURL(WEATHER_URL, html, "text/html", "UTF-8", null)
        }
        try {
            assertTrue("Fixture probe timed out", complete.await(10, TimeUnit.SECONDS))
            return JSONObject(data.get())
        } finally {
            instrumentation.runOnMainSync { browser.destroy() }
        }
    }
}
