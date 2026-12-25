package app.pkuautobus

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate

open class PortalException(message: String) : Exception(message)
class LoginRequired : PortalException("登录已过期，请重新登录北大账户")
class UnsupportedPortal(message: String = "官网规则或数据已变化，请在官网办理") : PortalException(message)

fun interface PortalTransport {
    fun request(path: String, parameters: Map<String, String>, post: Boolean): JSONObject
}

class PortalClient(private val transport: PortalTransport) {
    private fun call(path: String, parameters: Map<String, String>, post: Boolean = false): JSONObject {
        val result = transport.request("/site/reservation/$path", parameters, post)
        val error = result.opt("e")?.toString()?.toIntOrNull() ?: throw UnsupportedPortal()
        if (error == 10042 || error == 100421) throw LoginRequired()
        if (error != 0) throw PortalException(result.optString("m", "官网请求失败").take(200))
        return result
    }

    fun verifyRoutes() {
        val data = call("list-name", mapOf("hall_id" to "1")).getJSONArray("d")
        val routes = (0 until data.length()).map { data.getJSONObject(it) }
        Route.entries.forEach { expected ->
            val found = routes.singleOrNull { it.getInt("id") == expected.id }
            if (found?.optString("name") != expected.portalName) throw UnsupportedPortal("班车线路已变化，请在官网确认")
        }
    }

    fun schedule(route: Route, clock: BusClock): Schedule {
        val rules = call("resource-info", mapOf("resource_id" to route.id.toString())).getJSONObject("d")
        if (rules.getInt("id") != route.id || rules.getString("name") != route.portalName) throw UnsupportedPortal()
        if (!rules.requiredFlag("apply_status")) throw PortalException("当前账户没有这条线路的预约权限")
        // shortcut: support the observed free individual bus flow; changed rules use the official portal.
        if (listOf("is_verify", "is_group", "is_notice", "show_reason").any { rules.requiredFlag(it) } ||
            rules.getInt("sub_type") != 0 || rules.getJSONObject("json_advanced_rule").getInt("mode") != 0) throw UnsupportedPortal()
        val date = clock.today()
        return parseSchedule(slots(route, date), route, date, clock.now())
    }

    private fun slots(route: Route, date: LocalDate, registration: Boolean = false): JSONArray {
        val params = mutableMapOf("resource_id" to route.id.toString(), "start_time" to date.toString(), "end_time" to date.toString())
        if (registration) params["info"] = "1"
        return call("resource-info-margin", params).getJSONObject("d").getJSONArray(route.id.toString())
    }

    fun reservations(date: LocalDate, activeOnly: Boolean = true): List<ReservationRecord> {
        val records = mutableListOf<ReservationRecord>()
        var page = 1
        var read = 0
        do {
            val result = call("my-list-time", mapOf("p" to page.toString(), "page_size" to "50", "status" to if (activeOnly) "2" else "0",
                "sort_time" to "true", "sort" to "asc", "date_sta" to date.toString(), "date_end" to date.toString())).getJSONObject("d")
            val data = result.getJSONArray("data")
            for (index in 0 until data.length()) parseReservation(data.getJSONObject(index), activeOnly)?.let(records::add)
            read += data.length()
            val total = result.getInt("total")
            if (read >= total) break
            if (data.length() == 0 || page >= 100) throw UnsupportedPortal("无法完整读取预约列表，请在官网核实")
            page++
        } while (true)
        return records.distinctBy { it.ticket.detailId }
    }

    fun book(departure: Departure) {
        val data = JSONArray().put(JSONObject().put("date", departure.key.date.toString())
            .put("period", departure.periodId).put("sub_resource_id", departure.subId))
        call("launch", mapOf("resource_id" to departure.route.id.toString(), "data" to data.toString(),
            "code" to "", "remarks" to "", "deduct_num" to "", "position_data" to ""), true)
    }

    fun boardingCode(ticket: Ticket) = qrCode(mapOf("id" to ticket.id.toString(), "type" to "0",
        "hall_appointment_data_id" to ticket.detailId.toString()))

    fun registrationCode(key: TripKey, clock: BusClock): String? {
        if (!key.inRegistrationWindow(clock.now())) return null
        val date = key.date
        if (reservations(date, false).any { it.ticket.key == key && it.status != ReservationStatus.CANCELLED }) return null
        // The portal's temporary registration selector sends the original yaxis text, without an appointment ID.
        val slots = slots(key.route, date, registration = true)
        for (index in 0 until slots.length()) {
            val slot = slots.getJSONObject(index)
            val row = slot.getJSONObject("row")
            if (row.getInt("total") <= 0 || row.getInt("margin") <= 0) continue
            val text = slot.getString("yaxis")
            if (slot.optString("date", date.toString()).trim() == date.toString() &&
                parsePortalTime("$date ${text.trim()}") == key.at && key.inRegistrationWindow(clock.now())) {
                return qrCode(mapOf("type" to "1", "resource_id" to key.route.id.toString(), "text" to text))
            }
        }
        return null
    }

    private fun qrCode(params: Map<String, String>): String {
        val data = call("get-sign-qrcode", params).getJSONObject("d")
        val payload = data.opt("code") as? String ?: throw UnsupportedPortal()
        if (payload.isBlank() || payload.length > 16_384) throw UnsupportedPortal("官网返回的乘车码无效，请打开官网核实")
        return payload
    }

    fun codeUsed(code: String): Boolean = call("code-is-used", mapOf("code" to code)).getJSONObject("d").requiredFlag("is_used")

    fun cancel(ticket: Ticket) {
        if (!ticket.canCancel) throw PortalException("官网当前不允许取消此预约")
        call("single-time-cancel", mapOf("appointment_id" to ticket.id.toString(), "data_id[0]" to ticket.detailId.toString()), true)
    }

    companion object {
        fun parseSchedule(slots: JSONArray, route: Route, date: LocalDate, now: Instant): Schedule {
            if (date != now.atZone(CAMPUS_ZONE).toLocalDate()) return Schedule()
            var recent: TripKey? = null
            val departures = (0 until slots.length()).mapNotNull { index ->
                val slot = slots.getJSONObject(index)
                val row = slot.getJSONObject("row")
                val slotDate = slot.getString("date").trim()
                if (slotDate != date.toString()) throw UnsupportedPortal("官网返回了不同日期的班次")
                val status = row.getInt("status")
                if (status !in 0..1 || row.getInt("total") <= 0) return@mapNotNull null
                val at = parsePortalTime("$slotDate ${slot.getString("yaxis").trim()}")
                if (at <= now) {
                    val key = TripKey(route, at)
                    if (key.inRegistrationWindow(now) && (recent == null || at > recent.at)) recent = key
                    return@mapNotNull null
                }
                if (status != 1 || row.getDouble("price") != 0.0 || row.getInt("margin") <= 0) return@mapNotNull null
                val period = slot.getInt("time_id")
                val sub = slot.getInt("sub_id")
                if (period <= 0 || sub < 0) throw UnsupportedPortal()
                Departure(route, at, period, sub)
            }
            return Schedule(departures.sortedBy { it.at }, recent)
        }

        fun parseReservation(data: JSONObject, activeOnly: Boolean): ReservationRecord? {
            val route = Route.fromId(data.getInt("resource_id")) ?: return null
            val id = data.getLong("id")
            val detail = data.getLong("hall_appointment_data_id")
            if (id <= 0 || detail <= 0) throw UnsupportedPortal()
            val at = parsePortalTime(data.getString("appointment_tim"))
            val status = if (activeOnly) ReservationStatus.ACTIVE else when (data.getString("status_name").trim()) {
                "已预约" -> ReservationStatus.ACTIVE
                "已取消", "已撤销" -> ReservationStatus.CANCELLED
                "已签到" -> ReservationStatus.USED
                "未签到", "已过期" -> ReservationStatus.EXPIRED
                else -> ReservationStatus.UNKNOWN
            }
            return ReservationRecord(Ticket(id, detail, route, at, data.optJSONObject("resource_address")?.optString("text") ?: "",
                data.requiredFlag("is_cancel")), status)
        }
    }
}

private fun JSONObject.requiredFlag(key: String): Boolean = when (opt(key)?.toString()) {
    "true", "1" -> true
    "false", "0" -> false
    else -> throw UnsupportedPortal("官网状态无法识别，请在官网核实")
}
