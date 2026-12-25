package app.pkuautobus

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.IOException
import java.util.concurrent.Executors

class BusApplication : Application() {
    lateinit var model: BusModel
    override fun onCreate() {
        super.onCreate()
        val clock = BusClock()
        model = BusModel(PortalClient(PortalHttp(clock)), clock, TicketStore(this))
    }
}

class BusModel(val client: PortalClient, val clock: BusClock, private val store: TicketStore) {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var foreground = false
    private var generation = 0
    private var nextStatusCheck = 0L
    private var nextCodeCheck = 0L
    private var backoff = 2_000L
    private var storageFailed = false
    private val usedIds = mutableSetOf<Long>()
    private val checkedIn = mutableSetOf<TripKey>()
    var onChange: (() -> Unit)? = null
    var route: Route? = null; private set
    var manualRoute = false; private set
    var tickets: List<Ticket> = emptyList(); private set
    var selected: Ticket? = null; private set
    var departures: List<Departure> = emptyList(); private set
    val preview get() = departures.firstOrNull()
    var registration: Registration? = null; private set
    var pending: PendingAction? = null; private set
    var busy = false; private set
    var loginRequired = false; private set
    var status = "正在连接北大预约系统…"; private set
    var stale = true; private set
    val canSubmit get() = !busy && pending == null && !loginRequired && !storageFailed && !stale

    init {
        try {
            val saved = store.load()
            selected = saved.ticket?.takeIf { it.unexpired(clock.now()) }
            tickets = listOfNotNull(selected)
            pending = saved.pending
            status = if (pending != null) "上次操作结果待核实，正在检查官网…" else if (selected != null) "正在核实乘车码状态…" else status
            if (selected != saved.ticket) persist()
        } catch (_: Exception) {
            storageFailed = true
            status = "本地预约记录无法读取，请先在官网核实，再重新登录"
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!foreground) return
            expire()
            val now = SystemClock.elapsedRealtime()
            if (!busy && !loginRequired && !storageFailed) {
                when {
                    now >= nextStatusCheck -> refresh()
                    now >= nextCodeCheck -> checkCode()
                }
            }
            main.postDelayed(this, 1_000)
        }
    }

    fun resume() {
        foreground = true
        main.removeCallbacks(tick)
        nextStatusCheck = 0
        if (loginRequired && !busy && !storageFailed) refresh() else changed()
        main.post(tick)
    }
    fun pause() { foreground = false; main.removeCallbacks(tick) }

    fun selectRoute(value: Route, manual: Boolean) {
        if (selected?.unexpired(clock.now()) == true || pending != null || (!manual && (manualRoute || route == value))) return
        route = value
        manualRoute = manual
        clearSchedule()
        nextStatusCheck = 0
        if (busy || storageFailed) changed() else refresh()
    }
    fun resetOrigin() {
        route = null; manualRoute = false
        clearSchedule()
        nextStatusCheck = 0
        changed()
    }

    fun selectTicket(detailId: Long) {
        if (busy || pending != null || selected?.detailId == detailId) return
        selected = tickets.firstOrNull { it.detailId == detailId && it.unexpired(clock.now()) } ?: return
        persist()
        nextCodeCheck = 0
        refresh()
    }

    private fun clearSchedule() {
        departures = emptyList()
        registration = null
    }

    private data class RefreshResult(
        val tickets: List<Ticket>, val schedule: Schedule, val registration: Registration?,
        val notice: String?, val resolved: ReservationRecord?, val pendingExpired: Boolean
    )

    fun refresh() {
        if (busy || storageFailed) return
        val saved = selected
        val action = pending
        val direction = route
        val previous = registration
        work({
            client.verifyRoutes()
            var active = loadActive()
            val resolved = action?.let { resolvedPending(it, client.reservations(it.key.date, false)) }
            val pendingExpired = action != null && clock.now() >= action.key.expiresAt
            val target = active.preferred(saved)
            if (target != null) {
                val code = saved?.takeIf { it.detailId == target.detailId }?.code ?: client.boardingCode(target)
                active = active.map { if (it.detailId == target.detailId) it.copy(code = code) else it }
            }
            val schedule = if (active.isEmpty() && direction != null && (action == null || resolved != null || pendingExpired))
                client.schedule(direction, clock) else Schedule()
            var warning: String? = null
            val temporary = schedule.recent?.takeIf { it !in checkedIn }?.let { key ->
                try {
                    previous?.takeIf { it.key == key } ?: client.registrationCode(key, clock)?.let { Registration(key, it) }
                } catch (error: LoginRequired) {
                    throw error
                } catch (_: Exception) {
                    warning = "临时登记码加载失败，请刷新或打开官网"
                    null
                }
            }
            RefreshResult(active, schedule, temporary, warning, resolved, pendingExpired)
        }, { result ->
            loginRequired = false
            stale = false
            val now = clock.now()
            tickets = result.tickets.filter { it.unexpired(now) }
            selected = tickets.preferred(saved)
            clearSchedule()
            if (direction == route && selected == null) {
                departures = result.schedule.upcoming.dropWhile { it.at <= now }
                registration = result.registration?.takeIf { it.key.inRegistrationWindow(now) }
            }
            if (result.resolved != null || result.pendingExpired) pending = null
            status = when {
                pending != null -> "操作结果仍待核实，请勿重复提交；可打开官网查看"
                result.resolved?.status == ReservationStatus.CANCELLED -> "预约已取消"
                result.resolved?.status == ReservationStatus.USED -> "已签到，祝旅途顺利"
                result.pendingExpired -> "该班次已结束；历史操作结果请到官网核实"
                selected == null && saved != null -> "此预约已不在待乘车列表，请到官网查看状态"
                direction == route -> result.notice.orEmpty()
                else -> ""
            }
            backoff = 2_000
            nextStatusCheck = if (direction != route) 0 else SystemClock.elapsedRealtime() + 30_000
            nextCodeCheck = SystemClock.elapsedRealtime() + 2_000
            if (selected != saved || pending != action) persist()
        })
    }

    private fun List<Ticket>.preferred(saved: Ticket?) =
        firstOrNull { it.detailId == saved?.detailId } ?: minByOrNull { it.at }

    private fun loadActive(): List<Ticket> {
        val today = clock.today()
        val dates = mutableListOf(today)
        if (clock.now().atZone(CAMPUS_ZONE).toLocalTime() < java.time.LocalTime.of(0, 10)) dates += today.minusDays(1)
        val active = dates.flatMap { client.reservations(it) }.map { it.ticket }
        val now = clock.now()
        return active.filter { it.detailId !in usedIds && it.unexpired(now) }.distinctBy { it.detailId }
    }

    private sealed interface BookResult {
        data class Existing(val tickets: List<Ticket>) : BookResult
        data class Changed(val departures: List<Departure>) : BookResult
        data class Sent(val ticket: Ticket?) : BookResult
    }

    fun book(departure: Departure) {
        if (!canSubmit || selected != null || departure !in departures || departure.at <= clock.now()) return
        var writeStarted = false
        var accepted = false
        val action = PendingAction(ActionKind.BOOK, departure.key)
        work({
            val existing = loadActive()
            if (existing.isNotEmpty()) return@work BookResult.Existing(existing)
            val available = client.schedule(departure.route, clock).upcoming
            val fresh = available.singleOrNull { it == departure } ?: return@work BookResult.Changed(available)
            store.save(SavedState(null, action))
            writeStarted = true
            client.book(fresh)
            accepted = true
            val ticket = loadActive().firstOrNull { it.key == fresh.key }
            BookResult.Sent(ticket)
        }, { result ->
            when (result) {
                is BookResult.Existing -> {
                    tickets = result.tickets; selected = tickets.minByOrNull { it.at }; clearSchedule()
                    status = "已有待乘车预约，正在加载乘车码…"
                }
                is BookResult.Changed -> {
                    if (route == departure.route) departures = result.departures
                    status = "所选班次已变化，请重新选择"
                }
                is BookResult.Sent -> {
                    pending = if (result.ticket == null) action else null
                    selected = result.ticket
                    tickets = listOfNotNull(selected)
                    clearSchedule()
                    status = if (selected == null) "预约结果待核实，请勿重复预约" else "预约成功，正在加载乘车码…"
                }
            }
            if (result is BookResult.Changed) nextStatusCheck = SystemClock.elapsedRealtime() + 30_000
            else {
                if (pending == null) persist()
                nextStatusCheck = 0
            }
        }, { writeFailed(action, it, writeStarted, accepted) })
    }

    fun cancelConfirmed(detailId: Long) {
        val ticket = selected?.takeIf { it.detailId == detailId } ?: return
        if (!canSubmit || !ticket.canCancel) return
        var writeStarted = false
        var accepted = false
        val action = PendingAction(ActionKind.CANCEL, ticket.key, ticket.detailId)
        work({
            val fresh = loadActive().firstOrNull { it.detailId == ticket.detailId } ?: throw PortalException("此预约已不可取消，请刷新状态")
            if (!fresh.canCancel) throw PortalException("官网当前不允许取消此预约")
            store.save(SavedState(ticket, action))
            writeStarted = true
            client.cancel(fresh)
            accepted = true
            client.reservations(action.key.date, false)
        }, { records ->
            if (resolvedPending(action, records) != null) {
                removeTicket(ticket)
                status = "预约已取消"
                persist()
            } else {
                pending = action; stale = true
                status = "取消请求已提交，正在核实结果…"
            }
            nextStatusCheck = 0
        }, { writeFailed(action, it, writeStarted, accepted) })
    }

    private fun writeFailed(action: PendingAction, error: Exception, started: Boolean, accepted: Boolean) {
        failed(error)
        if (!started) return
        // After acceptance even a login error can mean only the readback failed.
        if (accepted || error !is PortalException || error is UnsupportedPortal) {
            pending = action
            clearSchedule()
            status = if (action.kind == ActionKind.BOOK) "预约结果待核实，请勿重复预约；点击刷新或打开官网"
                else "取消结果待核实，乘车码状态未更新；请刷新或打开官网"
        } else persist()
    }

    private fun removeTicket(ticket: Ticket) {
        tickets = tickets.filterNot { it.detailId == ticket.detailId }
        selected = tickets.minByOrNull { it.at }
    }

    private fun checkCode() {
        val ticket = selected
        val temporary = registration
        val code = ticket?.code ?: temporary?.code ?: return
        work({ client.codeUsed(code) }, { used ->
            if (used) {
                if (ticket != null) {
                    usedIds += ticket.detailId
                    checkedIn += ticket.key
                    removeTicket(ticket)
                    persist()
                } else if (temporary != null) {
                    checkedIn += temporary.key
                    registration = null
                }
                status = "已签到，祝旅途顺利"
                nextStatusCheck = 0
            }
            nextCodeCheck = SystemClock.elapsedRealtime() + 2_000
        }, silent = true)
    }

    private fun expire() {
        val now = clock.now()
        val expiredRegistration = registration?.key?.inRegistrationWindow(now) == false
        if (expiredRegistration || preview?.let { it.at <= now } == true) {
            if (expiredRegistration) registration = null
            departures = departures.dropWhile { it.at <= now }
        } else if (selected?.unexpired(now) == false) {
            tickets = tickets.filter { it.unexpired(now) }
            selected = tickets.minByOrNull { it.at }
            status = "乘车码已过期"
            persist()
        } else return
        nextStatusCheck = 0
        changed()
    }

    fun clearForLogin() {
        generation++
        selected = null; tickets = emptyList(); clearSchedule()
        loginRequired = false; stale = true; usedIds.clear(); checkedIn.clear()
        // Reauthentication must not erase an uncertain write and permit a duplicate submission.
        status = "请在北大官网完成登录"
        storageFailed = false
        persist()
        nextStatusCheck = 0
        changed()
    }

    private fun persist() {
        try { store.save(SavedState(selected, pending)) } catch (_: Exception) {
            storageFailed = true; status = "无法安全保存预约记录，请到官网核实后重新登录"
        }
    }

    private fun failed(error: Exception) {
        stale = true
        loginRequired = error is LoginRequired
        if (loginRequired) clearSchedule()
        status = if (selected != null || registration != null) "状态未更新 · ${friendly(error)}" else friendly(error)
        backoff = (backoff * 2).coerceAtMost(30_000)
        nextStatusCheck = SystemClock.elapsedRealtime() + backoff
        nextCodeCheck = nextStatusCheck
    }

    private fun friendly(error: Exception): String = when (error) {
        is PortalException -> error.message ?: "官网请求失败"
        is IOException -> "网络连接失败，请刷新或打开官网"
        else -> "官网数据无法识别，请打开官网核实"
    }

    private fun <T> work(task: () -> T, success: (T) -> Unit, failure: (Exception) -> Unit = ::failed, silent: Boolean = false) {
        if (busy) return
        busy = true
        val version = generation
        if (!silent) changed()
        worker.execute {
            val result = runCatching(task)
            main.post {
                busy = false
                if (version == generation) result.fold(success) { failure(it as? Exception ?: Exception("操作失败")) }
                changed()
            }
        }
    }
    private fun changed() { onChange?.invoke() }
    fun dispose() { pause(); worker.shutdownNow(); onChange = null }
}
