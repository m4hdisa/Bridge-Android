package io.github.m4hdisa.bridge

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant

/** Firefox VPN: what Arman VPN's core answers, read the way the Windows app reads it, and its place in the config. */
class FoxTest {
    @Test
    fun accountsShowWhatIsLeftAndWhenItResets() {
        val now = Instant.parse("2026-12-07T12:00:00Z").toEpochMilli()
        val json = JSONObject(
            """{"accounts":[
              {"id":1,"email":"a@example.com","status":"ready","active":true,"usage":{"limit_bytes":50000000000,"remaining_bytes":34000000000,"reset_at":"2026-12-25T00:00:00Z"}},
              {"id":"b","name":"b@example.com","status":"reauth_required","usage":{"unlimited":true}}]}""",
        )
        val (a, b) = Fox.accounts(json)
        assertEquals("1", a.id)
        assertTrue(a.ready)
        assertEquals(68, a.share)
        assertEquals(18, a.daysLeft(now))
        assertEquals("b@example.com", b.email)
        assertFalse(b.ready)
        assertTrue(b.needsSignIn)
        assertNull(b.share)
        assertEquals(emptyList<Fox.Account>(), Fox.accounts(JSONObject("{}")))
    }

    @Test
    fun locationsLeaveOutTheCoresOwnRecommendedEntry() {
        val list = """[{"code":"REC","name":"Recommended"},{"code":"de","name":"Germany","city":"Frankfurt","ping_ms":96},{"code":"AR","name":"Argentina","city":"Argentina","ping_error":"timeout"},{"code":"NL","name":"Netherlands"}]"""
        val locations = Fox.locations(list)
        assertEquals(listOf("DE", "AR", "NL"), locations.map { it.code })
        assertEquals(96, locations[0].pingMs)
        assertEquals(-1, locations[1].pingMs)
        assertNull(locations[2].pingMs)
        // Both forms the core may answer with.
        assertEquals(locations, Fox.locations(JSONObject().put("locations", JSONArray(list)).toString()))
        // A city that only repeats the country isn't shown.
        assertEquals("Frankfurt", Fox.cityOf(locations[0], "Germany"))
        assertNull(Fox.cityOf(locations[1], "Argentina"))
    }

    @Test
    fun aSignInSaysWhatItNeedsNext() {
        val captcha = Fox.signIn(JSONObject("""{"id":"s1","step":"need_captcha","captcha":"data:image/png;base64,AAAA"}"""))
        assertTrue(captcha.asks)
        assertFalse(captcha.finished)
        assertEquals("data:image/png;base64,AAAA", captcha.captcha)
        // Only an inline picture is shown, never an address to fetch.
        assertNull(Fox.signIn(JSONObject("""{"id":"s1","step":"need_captcha","captcha":"https://example.com/x.png"}""")).captcha)
        val failed = Fox.signIn(JSONObject("""{"id":"s1","step":"failed","error":"bad","error_code":"wrong_password"}"""))
        assertTrue(failed.finished)
        assertEquals("wrong_password", failed.errorCode)
        assertEquals(10810, Fox.portOf("127.0.0.1:10810", 1))
        assertEquals(1, Fox.portOf("nonsense", 1))
        assertEquals(1, Fox.portOf(null, 1))
    }

    @Test
    fun firefoxVpnIsInTheConfigOnlyWhenChosenAndNeverInAuto() {
        val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
        val servers = (0..1).map { "id$it" to ShareLink.parse("vless://$uuid@203.0.113.${it + 1}:443?security=tls&sni=s$it.example.com#S$it") }
        fun input(selected: String, foxPort: Int?) = BoxInput(
            servers, selected, servers.map { it.first }, false, null, null, LocalAccess(9090, "", "secret"), LocalAccess(2080, "user", "pass"),
            foxPort = foxPort, cachePath = File("build/cache.db").absolutePath.replace('\\', '/'),
        )
        val built = BoxConfig.build(input(Fox.ID, 10810))
        val outbounds = JSONObject(built.json).getJSONArray("outbounds").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.associateBy { it.getString("tag") }
        val fox = outbounds.getValue(BoxConfig.FOX_TAG)
        assertEquals("socks", fox.getString("type"))
        assertEquals(10810, fox.getInt("server_port"))
        assertEquals(BoxConfig.FOX_TAG, outbounds.getValue("proxy").getString("default"))
        val auto = outbounds.getValue(AUTO).getJSONArray("outbounds")
        assertFalse((0 until auto.length()).any { auto.getString(it) == BoxConfig.FOX_TAG })
        assertFalse(JSONObject(BoxConfig.build(input("id0", null)).json).toString().contains("\"tag\":\"firefox\""))
    }
}
