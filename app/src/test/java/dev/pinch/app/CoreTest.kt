package dev.pinch.app

import dev.pinch.app.art.Clawd
import dev.pinch.app.art.Frame
import dev.pinch.app.art.Pix
import dev.pinch.app.art.Scenes
import dev.pinch.app.art.Skins
import dev.pinch.app.art.Stage
import dev.pinch.app.art.Themes
import dev.pinch.app.data.History
import dev.pinch.app.data.Level
import dev.pinch.app.data.Limit
import dev.pinch.app.data.Plan
import dev.pinch.app.data.Usage
import dev.pinch.app.data.UsageRepo
import dev.pinch.app.data.sameWindow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate

class CoreTest {

    @Test fun parsesLimitsArray() {
        val json = JSONObject(
            """{"limits":[
                {"kind":"session","percent":42.4,"resets_at":"2026-10-22T18:00:00+00:00"},
                {"kind":"weekly_all","percent":31,"resets_at":"2026-10-26T05:59:00Z"},
                {"kind":"weekly_scoped","percent":19,"resets_at":null,"scope":{"model":{"display_name":"Fable"}}},
                {"kind":"weekly_scoped","percent":7,"scope":{"model":{"display_name":"Sonnet"}}}
            ]}"""
        )
        val u = Usage.parse(json, now = 0)
        assertEquals(42, u.session!!.percent)
        assertEquals(58, u.sessionLeft)
        assertEquals(31, u.weekly!!.percent)
        assertEquals("Fable", u.topModel!!.label)
        assertNull(u.models[0].resetsAt)
        assertEquals(4, u.heartHalves) // ceil(58 * 6 / 100)
        val back = Usage.fromCache(u.toJson())!!
        assertEquals(u.session, back.session)
        assertEquals(u.models, back.models)
    }

    @Test fun parsesLegacyFields() {
        val json = JSONObject(
            """{"five_hour":{"utilization":100.0,"resets_at":"2026-10-22T18:00:00Z"},
                "seven_day":{"utilization":12.6,"resets_at":null},
                "seven_day_opus":null,
                "extra_usage":{"is_enabled":true,"monthly_limit":20000}}"""
        )
        val u = Usage.parse(json)
        assertEquals(100, u.session!!.percent)
        assertEquals(0, u.heartHalves)
        assertEquals(13, u.weekly!!.percent)
        assertNull(u.weekly!!.resetsAt)
        assertEquals("", u.plan) // extra usage says nothing about the plan
        assertTrue(u.models.isEmpty())
    }

    @Test fun passedResetsSettleToZero() {
        val u = Usage(
            session = Limit("Session", 87, 1_000L),
            weekly = Limit("Week", 40, 9_000L),
            models = emptyList(), plan = "Pro", fetchedAt = 0
        )
        val s = u.settled(now = 2_000L)
        assertEquals(0, s.session!!.percent)
        assertNull(s.session!!.resetsAt)
        assertEquals(40, s.weekly!!.percent) // the week has not reset yet
        assertEquals(9_000L, s.nextReset)
        assertEquals(1_000L, u.nextReset)
    }

    @Test fun maxedWeekEmptiesTheHearts() {
        val u = Usage(Limit("Session", 4, 5_000L), Limit("Week", 100, 9_000L), emptyList(), "Pro", 0)
        assertTrue(u.weekMaxed)
        assertEquals(0, u.heartHalves)
        val state = UsageRepo.State(u, null, null)
        assertEquals(Clawd.Mood.DEAD, dev.pinch.app.widget.WidgetRenderer.moodOf(state, signedIn = true))
    }

    @Test fun historyGroupsWindows() {
        val h = 3_600_000L
        val pts = listOf(
            History.Point(0, 10, 5, 5 * h, 100 * h),
            History.Point(h, 60, 9, 5 * h, 100 * h),
            History.Point(2 * h, 40, 9, 5 * h + 2_000, 100 * h), // same window, reset time a second off
            History.Point(6 * h, 20, 12, 11 * h, 100 * h)
        )
        val sessions = History.sessions(pts)
        assertEquals(2, sessions.size)
        assertEquals(60, sessions[0].peak)
        assertEquals(20, sessions[1].peak)
    }

    @Test fun levels() {
        assertEquals(Level.OK, Level.of(59))
        assertEquals(Level.WARN, Level.of(60))
        assertEquals(Level.CRIT, Level.of(85))
        assertEquals(Level.DEAD, Level.of(100))
    }

    @Test fun seasons() {
        assertEquals("halloween", Themes.seasonal(LocalDate.of(2026, 10, 22)))
        assertEquals("christmas", Themes.seasonal(LocalDate.of(2026, 12, 24)))
        assertEquals("christmas", Themes.seasonal(LocalDate.of(2027, 1, 3)))
        assertEquals("valentine", Themes.seasonal(LocalDate.of(2027, 2, 14)))
        assertEquals("spring", Themes.seasonal(LocalDate.of(2027, 4, 1)))
        assertEquals("summer", Themes.seasonal(LocalDate.of(2027, 7, 1)))
        assertEquals("classic", Themes.seasonal(LocalDate.of(2027, 9, 10)))
        for (t in Themes.ALL) assertEquals(t.id, Themes.byId(t.id).id)
    }

    @Test fun everySkinParsesAndEveryThemeSkinExists() {
        val dir = listOf(File("src/main/assets/skins"), File("app/src/main/assets/skins")).first { it.isDirectory }
        val ids = dir.listFiles()!!.filter { it.name.endsWith(".txt") }.map { f ->
            val s = Skins.parse(f.nameWithoutExtension, f.readText())
            assertNotNull(f.name, s)
            assertTrue(f.name, s!!.layers.isNotEmpty())
            assertTrue(f.name, s.layers.all { l -> l.px.all { (x, _) -> x in 0 until Clawd.W } })
            s.id
        }.toSet()
        for (t in Themes.ALL) assertTrue(t.skin, t.skin == "classic" || t.skin in ids)
    }

    @Test fun drawsEveryAnimationAndScene() {
        val crown = Skins.parse("crown", "---\nname: Crown\ng: #FBBF24\n---\n.....g...g...g....\n")!!
        val frames = Clawd.SEQS.values.flatten() + Clawd.celebrate() +
            Clawd.Mood.values().flatMap { m -> (0..6).flatMap { h -> Stage.loop(m, h, 40, 140).map { it.f } } }
        for (f in frames) {
            val p = Pix(Clawd.CANVAS_W, Clawd.CANVAS_H + Scenes.GROUND)
            Clawd.draw(p, f, crown, Clawd.ORIGIN_X, Clawd.ORIGIN_Y, 0xFFFFFFFF.toInt())
        }
        // The default pose: body colour on his chest, his eyes black, the crown on his head.
        val p = Clawd.render(Frame(), crown, 0)
        assertEquals(Skins.CLASSIC.body, p.px[(Clawd.ORIGIN_Y + 4) * p.w + Clawd.ORIGIN_X + 9])
        assertEquals(Skins.CLASSIC.eyes, p.px[(Clawd.ORIGIN_Y + 2) * p.w + Clawd.ORIGIN_X + 5])
        assertEquals(Pix.color("#FBBF24"), p.px[(Clawd.ORIGIN_Y - 1) * p.w + Clawd.ORIGIN_X + 5])
        for (t in Themes.ALL) for (h in intArrayOf(3, 12, 20)) {
            val bg = Scenes.background(t.scene, 140, h)
            val beats = Stage.loop(Clawd.Mood.IDLE, 6, 40, 140)
            for (k in beats.indices) Stage.compose(bg, t.scene, h, k, beats.size, beats[k], crown)
        }
    }

    @Test fun propsDrawForEveryFrame() {
        for (id in listOf("chef", "programmer", "wizard", "detective", "bughunter")) {
            val skin = dev.pinch.app.art.Skin(id, id, Skins.CLASSIC.body, Skins.CLASSIC.eyes, emptyList())
            val bg = Scenes.background("beach", 120, 12)
            val beats = Stage.loop(Clawd.Mood.IDLE, 6, 30, 120, id)
            var drew = false
            for (t in beats.indices) {
                val p = Stage.compose(bg, "beach", 12, t, beats.size, beats[t], skin)
                if (!p.px.contentEquals(Stage.compose(bg, "beach", 12, t, beats.size, beats[t], Skins.CLASSIC).px)) drew = true
            }
            assertTrue(id, drew)
        }
    }

    /** On the widget he rests right of the big number but his idle trot crosses under it. */
    @Test fun idleCrabRoamsTheWholeStage() {
        val w = 136; val from = 38
        for (pct in intArrayOf(0, 42, 100)) {
            val home = Stage.home(w, pct, from)
            assertTrue(home in from..Stage.maxX(w))
            val xs = Stage.loop(Clawd.Mood.IDLE, 6, home, w).map { it.x }
            assertTrue("$pct ${xs.min()}..${xs.max()}", xs.max() - xs.min() >= 60)
            assertTrue("$pct reaches under the number", pct == 0 || xs.min() < from)
        }
    }

    /** Loops must be seamless: full length, and the crab ends where he started, standing normally. */
    @Test fun loopsAreSeamless() {
        for (skin in listOf("", "chef", "programmer", "wizard", "detective", "bughunter")) for (m in Clawd.Mood.values()) for (h in 0..6) for (w in intArrayOf(40, 90, 160, 200)) for (pct in intArrayOf(0, 50, 100)) {
            val home = Stage.home(w, pct, from = if (w >= 160) 38 else 0)
            val b = Stage.loop(m, h, home, w, skin)
            assertEquals(Stage.LOOP, b.size)
            assertEquals("$skin $m $h $w $pct", b.first().x, b.last().x)
            for (beat in b) assertTrue(beat.x in 0..Stage.maxX(w))
            // Walking never takes both legs off the ground on consecutive frames.
            for (i in 1 until b.size) assertTrue(b[i - 1].f.feet in setOf("both", "tucked") || b[i].f.feet in setOf("both", "tucked") || b[i - 1].f.flip)
        }
    }

    @Test fun mergesBothApiShapes() {
        val json = JSONObject(
            """{"five_hour":{"utilization":12,"resets_at":"2026-10-22T18:00:00Z"},
                "seven_day":{"utilization":30,"resets_at":"2026-10-26T05:59:00Z"},
                "seven_day_opus":{"utilization":3,"resets_at":null},
                "seven_day_sonnet":null,
                "seven_day_oauth_apps":{"utilization":50},
                "limits":[{"kind":"weekly_scoped","percent":22,"resets_at":null,"scope":{"model":{"display_name":"Fable"}}}]}"""
        )
        val u = Usage.parse(json)
        assertEquals(12, u.session!!.percent)
        assertEquals(30, u.weekly!!.percent)
        assertEquals(listOf("Fable", "Opus"), u.models.map { it.label })
        assertEquals("Fable", u.topModel!!.label)
    }

    /** A tap on the name or dots goes to the next account, and after the last back to the first. */
    @Test fun nextAccountLoops() {
        val ids = listOf("a1", "a3", "a2")
        assertEquals("a3", Accounts.nextOf(ids, "a1"))
        assertEquals("a2", Accounts.nextOf(ids, "a3"))
        assertEquals("a1", Accounts.nextOf(ids, "a2"))
        // An account that was removed: start again at the first.
        assertEquals("a1", Accounts.nextOf(ids, "gone"))
        assertEquals("a1", Accounts.nextOf(listOf("a1"), "a1"))
    }

    /** The same Claude account added twice is caught by who the token response says it is. */
    @Test fun identityFromTokenResponse() {
        val a = JSONObject("""{"access_token":"x","account":{"uuid":"u1","email_address":"e"},"organization":{"uuid":"o1"}}""")
        val b = JSONObject("""{"access_token":"x","account":{"uuid":"u1"},"organization":{"uuid":"o2"}}""")
        assertEquals("u1:o1", dev.pinch.app.auth.ClaudeAuth.identity(a))
        // Same person, another organisation: another set of limits, so another account.
        assertTrue(dev.pinch.app.auth.ClaudeAuth.identity(a) != dev.pinch.app.auth.ClaudeAuth.identity(b))
        // Nothing to go by: no check, rather than a wrong one.
        assertNull(dev.pinch.app.auth.ClaudeAuth.identity(JSONObject("""{"access_token":"x"}""")))
    }

    @Test fun alertsWarnOncePerThresholdAndWindow() {
        val two = setOf(80, 95)
        val w1 = 1_000L
        assertNull(Alerts.warnFor(Limit("Session", 79, w1), null, two))
        assertEquals(80, Alerts.warnFor(Limit("Session", 80, w1), null, two))
        // Already said 80 for this window: quiet until 95.
        assertNull(Alerts.warnFor(Limit("Session", 90, w1), "$w1:80", two))
        assertEquals(95, Alerts.warnFor(Limit("Session", 96, w1), "$w1:80", two))
        assertNull(Alerts.warnFor(Limit("Session", 100, w1), "$w1:95", two))
        // Jumping straight past both says the higher one only.
        assertEquals(95, Alerts.warnFor(Limit("Session", 97, w1), null, two))
        // A new window starts quiet again.
        assertEquals(80, Alerts.warnFor(Limit("Session", 81, w1 + 5 * 3_600_000L), "$w1:95", two))
        assertNull(Alerts.warnFor(null, null, two))
    }

    @Test fun alertsFollowThePickedLevels() {
        val w = 1_000L
        fun at(pct: Int, said: String?, vararg levels: Int) = Alerts.warnFor(Limit("Session", pct, w), said, levels.toSet())
        assertNull(at(100, null)) // none picked
        assertEquals(50, at(55, null, 50, 100))
        assertNull(at(99, "$w:50", 50, 100))
        assertEquals(100, at(100, "$w:50", 50, 100))
        // A lower level added later has already been passed: a higher one was said.
        assertNull(at(85, "$w:80", 50, 80))
    }

    @Test fun planComesFromTheProfile() {
        fun plan(org: String, account: String = "{}") = Plan.nameFrom(JSONObject("""{"account":$account,"organization":$org}"""))
        // Pro with extra usage used to be called Max.
        assertEquals("Pro", plan("""{"organization_type":"claude_pro","rate_limit_tier":"default_claude_ai","has_extra_usage_enabled":true}"""))
        assertEquals("Max 5x", plan("""{"organization_type":"claude_max","rate_limit_tier":"default_claude_max_5x"}"""))
        assertEquals("Max 20x", plan("""{"organization_type":"claude_max","rate_limit_tier":"default_claude_max_20x","plan_display_name":"Claude Max"}"""))
        assertEquals("Max", plan("""{"organization_type":"claude_max","rate_limit_tier":"something_new"}"""))
        assertEquals("Ultra", plan("""{"organization_type":"claude_max","rate_limit_tier":"default_claude_max_20x","plan_display_name":"Ultra"}"""))
        assertEquals("Pro", plan("""{"organization_type":null,"plan_display_name":null}""", """{"has_claude_pro":true}"""))
        assertEquals("", plan("""{"organization_type":"claude_new"}"""))
        assertEquals("", Plan.nameFrom(JSONObject("{}")))
    }

    @Test fun updateVersionsCompare() {
        assertTrue(Updates.isNewer("1.4.0", "1.3.0"))
        assertTrue(Updates.isNewer("1.10.0", "1.9.2"))
        assertTrue(Updates.isNewer("2", "1.9.9"))
        assertTrue(!Updates.isNewer("1.3.0", "1.3.0"))
        assertTrue(!Updates.isNewer("1.3", "1.3.0"))
        assertTrue(!Updates.isNewer("1.2.9", "1.3.0"))
        assertTrue(!Updates.isNewer("1.3.0-beta", "1.3.0"))
    }

    @Test fun parsesLatestRelease() {
        val ok = Updates.parse("""{"tag_name":"v1.4.0","html_url":"https://github.com/YoussefAbdelkawy/Pinch/releases/tag/v1.4.0","draft":false,"prerelease":false}""")
        assertEquals("1.4.0", ok?.version)
        // Only this repository's release pages are ever opened.
        assertNull(Updates.parse("""{"tag_name":"v9.0.0","html_url":"https://evil.example/releases/tag/v9.0.0"}"""))
        assertNull(Updates.parse("""{"tag_name":"v1.5.0","html_url":"https://github.com/YoussefAbdelkawy/Pinch/releases/tag/v1.5.0","prerelease":true}"""))
        assertNull(Updates.parse("not json"))
    }

    /** Anthropic's reset time wobbles by seconds: that is still the same window, so no second alert. */
    @Test fun wobblingResetTimeIsTheSameWindow() {
        val at = 1_790_000_000_000L
        val two = setOf(80, 95)
        assertNull(Alerts.warnFor(Limit("Session", 82, at + 1_300), "$at:80", two))
        assertEquals(80, Alerts.warnFor(Limit("Session", 82, at + 5 * 3_600_000L), "$at:80", two))
        assertNull(Alerts.warnFor(Limit("Week", 82, null), "null:80", two))
        assertTrue(sameWindow(at, at - 2_000))
        assertTrue(!sameWindow(at, null))
    }
}
