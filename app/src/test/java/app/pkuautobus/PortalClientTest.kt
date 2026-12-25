package app.pkuautobus

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class PortalClientTest {
    private val date = LocalDate.of(2026, 10, 15)
    private val now = parsePortalTime("$date 10:00")
    private fun slot(time: String, status: Int = 1, margin: Int = 5, price: Int = 0) = JSONObject()
        .put("date", "$date").put("yaxis", time).put("time_id", 40).put("sub_id", 0)
        .put("row", JSONObject().put("status", status).put("total", "900").put("margin", "$margin").put("price", price))
    private fun ok(data: Any) = JSONObject().put("e", 0).put("d", data)
    private fun record(id: Int = 2) = JSONObject().put("id", 1).put("hall_appointment_data_id", id)
        .put("resource_id", 7).put("appointment_tim", " 2026-10-15 10:10\r\n").put("status", 4)
        .put("status_name", "已签到").put("is_cancel", 0).put("resource_address", JSONObject().put("text", "测试站点"))

    @Test fun nextBusHasNoExtraBufferButMustBeFuture() {
        val rows = JSONArray().put(slot("09:59:59")).put(slot("10:00")).put(slot("10:00:20")).put(slot("10:00:01"))
        val schedule = PortalClient.parseSchedule(rows, Route.OUTBOUND, date, now)
        assertEquals(listOf(now.plusSeconds(1), now.plusSeconds(20)), schedule.upcoming.map { it.at })
        assertEquals(TripKey(Route.OUTBOUND, now), schedule.recent)
    }
    @Test fun schedulesNeverCrossMidnight() {
        val midnight = parsePortalTime("$date 00:00")
        val rows = JSONArray().put(slot("00:00"))
        assertEquals(Schedule(), PortalClient.parseSchedule(rows, Route.INBOUND, date, midnight.minusSeconds(1)))
        assertFalse(TripKey(Route.OUTBOUND, midnight.minusSeconds(1)).inRegistrationWindow(midnight))
    }
    @Test fun availabilityUsesLiveRowsAndRejectsPaidClosedFullOrDisabledSlots() {
        val rows = JSONArray().put(slot("10:10")).put(slot("11:00", 0)).put(slot("12:00", 3)).put(slot("13:00", 1, 0))
            .put(slot("14:00", 2)).put(slot("15:00", 1, 5, 10)).put(slot("16:00", 5))
        val parsed = PortalClient.parseSchedule(rows, Route.OUTBOUND, date, now).upcoming
        assertEquals(1, parsed.size)
        assertEquals(parsePortalTime("2026-10-15 10:10"), parsed.single().at)
        assertEquals(parsed, PortalClient.parseSchedule(JSONArray().put(slot("10:10", margin = 1)), Route.OUTBOUND, date, now).upcoming)
    }
    @Test(expected = UnsupportedPortal::class) fun differentDateIsNotSilentlyBooked() {
        PortalClient.parseSchedule(JSONArray().put(slot("10:10").put("date", "2026-10-16")), Route.OUTBOUND, date, now)
    }
    @Test fun latestExpiredRowIsNeverBookableAndOnlyCurrentWindowIsEligible() {
        val rows = JSONArray().put(slot("09:57", 0)).put(slot("09:52", 0)).put(slot("09:59", 5)).put(slot("11:00")).put(slot("10:10"))
        val schedule = PortalClient.parseSchedule(rows, Route.OUTBOUND, date, now)
        assertEquals(TripKey(Route.OUTBOUND, now.minusSeconds(180)), schedule.recent)
        assertEquals(listOf(600L, 3600L), schedule.upcoming.map { it.at.epochSecond - now.epochSecond })
        assertNull(PortalClient.parseSchedule(rows, Route.OUTBOUND, date, now.plusSeconds(420)).recent)
    }
    @Test fun temporaryCodeUsesTheExactOfficialSelectorTextWithoutBookingIds() {
        val key = TripKey(Route.OUTBOUND, now)
        val client = PortalClient { path, params, post ->
            assertFalse(post)
            when (path.substringAfterLast('/')) {
                "my-list-time" -> {
                    assertEquals("0", params["status"])
                    ok(JSONObject().put("total", 0).put("data", JSONArray()))
                }
                "resource-info-margin" -> {
                    assertEquals("1", params["info"])
                    ok(JSONObject().put("7", JSONArray().put(slot("09:58", 0)).put(slot(" 10:00 ", 0))))
                }
                "get-sign-qrcode" -> {
                    assertEquals(mapOf("type" to "1", "resource_id" to "7", "text" to " 10:00 "), params)
                    ok(JSONObject().put("code", "exact registration\n"))
                }
                else -> error(path)
            }
        }
        assertEquals("exact registration\n", client.registrationCode(key, BusClock({ now })))
    }
    @Test fun priorCheckInOrUnavailableRegistrationDoesNotRequestACode() {
        val key = TripKey(Route.OUTBOUND, now.plusSeconds(600))
        for (checkedIn in listOf(true, false)) {
            val client = PortalClient { path, _, _ ->
                when (path.substringAfterLast('/')) {
                    "my-list-time" -> ok(JSONObject().put("total", 1).put("data", JSONArray().put(
                        if (checkedIn) record() else record().put("status_name", "已取消"))))
                    "resource-info-margin" -> {
                        assertFalse(checkedIn)
                        ok(JSONObject().put("7", JSONArray().put(slot("10:10", 0, 0))))
                    }
                    else -> error(path)
                }
            }
            assertNull(client.registrationCode(key, BusClock({ key.at })))
        }
    }
    @Test fun unrelatedRedirectsDoNotForceSignIn() {
        assertTrue(requiresLogin(401, null))
        assertTrue(requiresLogin(302, "https://iaaa.pku.edu.cn/iaaa/oauth.jsp"))
        assertTrue(requiresLogin(303, "/site/login/cas-login"))
        assertFalse(requiresLogin(302, "https://iaaa.pku.edu.cn.example.org/"))
        assertFalse(requiresLogin(302, "/maintenance"))
        assertFalse(requiresLogin(304, null))
        assertFalse(requiresLogin(200, "/site/login/"))
    }
    @Test fun recordTimeIsDepartureNotCreationTimeAndStatusFilterIsNotRecordStatus() {
        val data = record().put("create_time", "2026-10-14 09:00")
        assertEquals(ReservationStatus.USED, PortalClient.parseReservation(data, false)!!.status)
        val active = PortalClient.parseReservation(data, true)!!
        assertEquals(ReservationStatus.ACTIVE, active.status)
        assertEquals(parsePortalTime("2026-10-15 10:10"), active.ticket.at)
    }
    @Test fun cancelTargetsOnlyTheDisplayedDeparture() {
        var called = false
        val client = PortalClient { path, parameters, post ->
            assertEquals("/site/reservation/single-time-cancel", path)
            assertTrue(post)
            assertEquals(mapOf("appointment_id" to "51", "data_id[0]" to "73"), parameters)
            called = true; ok(JSONObject())
        }
        client.cancel(Ticket(51, 73, Route.INBOUND, parsePortalTime("2026-10-15 11:20"), "", true))
        assertTrue(called)
    }
    @Test fun bookingPreservesServerIdentifiersAndSingleSlot() {
        val client = PortalClient { path, params, post ->
            assertTrue(post); assertEquals("/site/reservation/launch", path)
            assertEquals("7", params["resource_id"])
            val data = JSONArray(params.getValue("data"))
            assertEquals(1, data.length()); assertEquals(40, data.getJSONObject(0).getInt("period"))
            assertEquals(0, data.getJSONObject(0).getInt("sub_resource_id"))
            assertEquals("2026-10-15", data.getJSONObject(0).getString("date"))
            ok(JSONObject())
        }
        client.book(Departure(Route.OUTBOUND, parsePortalTime("2026-10-15 10:10"), 40, 0))
    }
    @Test fun qrUsesTheReservationIdAndExactServerPayload() {
        val client = PortalClient { path, params, post ->
            assertFalse(post); assertEquals("/site/reservation/get-sign-qrcode", path)
            assertEquals(mapOf("id" to "1", "type" to "0", "hall_appointment_data_id" to "2"), params)
            ok(JSONObject().put("code", "opaque-code\n").put("name", "测试乘客\r\nTEST-ID\r\n测试学院"))
        }
        assertEquals("opaque-code\n", client.boardingCode(PortalClient.parseReservation(record(), true)!!.ticket))
    }
    @Test fun reservationPaginationIsComplete() {
        var calls = 0
        val client = PortalClient { _, params, _ ->
            calls++
            assertEquals("2", params["status"]); assertEquals("asc", params["sort"])
            assertEquals(date.toString(), params["date_sta"])
            ok(JSONObject().put("total", 2).put("data", JSONArray().put(record(params.getValue("p").toInt()))))
        }
        assertEquals(2, client.reservations(date).size)
        assertEquals(2, calls)
    }
    @Test(expected = LoginRequired::class) fun expiredSessionStopsBookingFlow() {
        PortalClient { _, _, _ -> JSONObject().put("e", 10042) }.verifyRoutes()
    }
    @Test(expected = UnsupportedPortal::class) fun changedRouteIdsAreNotGuessed() {
        PortalClient { _, _, _ -> ok(JSONArray().put(JSONObject().put("id", 7).put("name", "另一线路"))) }.verifyRoutes()
    }
    @Test(expected = UnsupportedPortal::class) fun unknownQrUsageStateDoesNotBecomeUnused() {
        PortalClient { _, _, _ -> ok(JSONObject().put("is_used", "unknown")) }.codeUsed("x")
    }
    @Test(expected = UnsupportedPortal::class) fun missingBookingRulesRequireOfficialPortal() {
        PortalClient { path, _, post ->
            assertFalse(post)
            assertEquals("/site/reservation/resource-info", path)
            ok(JSONObject().put("id", 7).put("name", Route.OUTBOUND.portalName).put("apply_status", true)
                .put("is_verify", 0).put("is_group", 0).put("show_reason", 0)
                .put("sub_type", 0).put("json_advanced_rule", JSONObject().put("mode", 0)))
        }.schedule(Route.OUTBOUND, BusClock({ now }))
    }
}
