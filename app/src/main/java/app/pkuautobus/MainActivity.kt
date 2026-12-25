package app.pkuautobus

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.Location
import android.location.LocationManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebStorage
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.edit
import androidx.core.location.LocationListenerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONArray
import java.time.Duration
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    private val model get() = (application as BusApplication).model
    private val handler = Handler(Looper.getMainLooper())
    private val locationManager by lazy { getSystemService(LOCATION_SERVICE) as LocationManager }
    private var locationListener: LocationListenerCompat? = null
    private val districts by lazy {
        DistrictDetector.read(JSONArray(assets.open("districts.json").bufferedReader().use { it.readText() }))
    }
    private var renderedCode: String? = null
    private var openingPortal = false
    private var shownTrips = emptyList<Departure>()
    private var shownKey: TripKey? = null
    private var shownKind = 0
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")
    private val dateFormat = DateTimeFormatter.ofPattern("MM月dd日 E", java.util.Locale.SIMPLIFIED_CHINESE)
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { locate(false) }
    private val locationTimeout = Runnable { stopLocation(); locationUnavailable() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.card).clipToOutline = true
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val side = ((dp(resources.configuration.screenWidthDp - 560) - bars.left - bars.right) / 2).coerceAtLeast(0)
            view.setPadding(side + bars.left, dp(4) + bars.top, side + bars.right, bars.bottom)
            insets
        }
        val screenWidth = resources.configuration.screenWidthDp
        if (screenWidth < 375) findViewById<View>(R.id.scene).apply {
            minimumHeight = dp(160)
            setPaddingRelative(dp(16), dp(10), dp(12), 0)
        }
        val qrSize = (screenWidth - 80).coerceIn(160, 280)
        findViewById<View>(R.id.qr_frame).layoutParams.apply { width = dp(qrSize); height = dp(qrSize) }
        val scroll = findViewById<ScrollView>(R.id.scroll)
        val heading = findViewById<View>(R.id.later_heading)
        heading.setOnClickListener { scroll.smoothScrollTo(0, heading.top) }
        var pullStart: Float? = null
        // The heading offers the same jump for TalkBack and keyboard users.
        @Suppress("ClickableViewAccessibility")
        scroll.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> pullStart = event.y.takeIf { scroll.scrollY == 0 }
                MotionEvent.ACTION_UP -> {
                    if (heading.isVisible && pullStart?.let { event.y - it > dp(72) } == true) heading.performClick()
                    pullStart = null
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> pullStart = null
            }
            false
        }
        val switch = View.OnClickListener {
            stopLocation()
            icon(R.id.switch_campus).animate().rotationBy(180f).setDuration(300).start()
            model.selectRoute(if (model.route == Route.OUTBOUND) Route.INBOUND else Route.OUTBOUND, true)
        }
        button(R.id.origin).setOnClickListener(switch)
        icon(R.id.switch_campus).setOnClickListener(switch)
        icon(R.id.refresh).setOnClickListener {
            it.animate().rotationBy(360f).setDuration(480).start()
            model.refresh()
            locate(false)
        }
        icon(R.id.official_portal).setOnClickListener { openPortal() }
        icon(R.id.account).setOnClickListener {
            if (model.loginRequired) openPortal() else showAccount()
        }
        button(R.id.cancel_reservation).setOnClickListener { confirmCancellation() }
        button(R.id.ticket_selector).setOnClickListener {
            val tickets = model.tickets
            AlertDialog.Builder(this).setTitle("选择乘车预约").setItems(tickets.map { it.label }.toTypedArray()) { _, index ->
                model.selectTicket(tickets[index].detailId)
            }.show()
        }
        findViewById<View>(R.id.about).setOnClickListener {
            val notices = listOf("THIRD_PARTY_NOTICES.txt", "LICENSE-APACHE-2.0.txt", "LICENSE-LUCIDE.txt").joinToString("\n\n") { name ->
                assets.open(name).bufferedReader().use { it.readText() }
            }
            val content = TextView(this).apply { text = notices; setTextIsSelectable(true); setPadding(dp(20), dp(12), dp(20), dp(12)) }
            AlertDialog.Builder(this).setTitle("开源许可").setView(ScrollView(this).apply { addView(content) })
                .setPositiveButton("关闭", null).show()
        }
    }

    override fun onResume() {
        super.onResume()
        openingPortal = false
        model.onChange = ::render
        model.resume()
        locate(true)
    }
    override fun onPause() {
        model.onChange = null
        model.pause()
        stopLocation()
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !openingPortal) model.resetOrigin()
    }

    private fun render() {
        val now = model.clock.now()
        val ticket = model.selected?.takeIf { it.unexpired(now) }
        val registration = model.registration?.takeIf { it.key.inRegistrationWindow(now) }
        val showQr = ticket != null || registration != null
        val departure = model.preview.takeUnless { showQr }
        val key = ticket?.key ?: registration?.key ?: departure?.key
        val kind = when {
            ticket != null -> R.string.boarding_label
            registration != null -> R.string.temporary_qr
            departure != null -> R.string.next_bus
            else -> R.string.today
        }
        val title = when {
            model.loginRequired -> "登录后查看班次"
            model.pending != null -> "正在核实预约"
            model.route == null -> "选择出发校区"
            model.busy -> "正在查询班次"
            model.stale -> "暂未获取班次"
            else -> "今日暂无班次"
        }
        text(R.id.kind).setText(kind)
        text(R.id.departure_detail).text = dateFormat.format((key?.at ?: now).atZone(CAMPUS_ZONE))
        text(R.id.departure_time).apply {
            text = key?.let { timeFormat.format(it.at.atZone(CAMPUS_ZONE)) } ?: title
            val compact = resources.configuration.screenWidthDp < 375 || resources.configuration.fontScale > 1.15f
            textSize = if (key == null) 23f else if (compact) 42f else 53f
        }
        text(R.id.depart).isVisible = key != null
        findViewById<View>(R.id.ticket).isVisible = showQr
        findViewById<View>(R.id.booking).isVisible = ticket == null
        text(R.id.registration_hint).isVisible = registration != null
        findViewById<View>(R.id.divider).isVisible = registration == null
        text(R.id.status).apply {
            text = model.status
            isVisible = model.pending != null || (text.isNotEmpty() && !model.busy && (!model.loginRequired || ticket != null))
        }
        findViewById<View>(R.id.loading).visibility = if (model.busy) View.VISIBLE else View.INVISIBLE
        icon(R.id.refresh).isEnabled = !model.busy
        icon(R.id.official_portal).isEnabled = !model.busy
        icon(R.id.account).apply {
            isEnabled = !model.busy
            contentDescription = if (model.loginRequired) "登录北大账户" else getString(R.string.account)
            tooltipText = contentDescription
        }
        button(R.id.cancel_reservation).isVisible = ticket != null
        button(R.id.reserve).isVisible = !showQr
        button(R.id.ticket_selector).isVisible = model.tickets.size > 1
        button(R.id.ticket_selector).isEnabled = !model.busy && model.pending == null
        text(R.id.ticket_route).isVisible = ticket != null
        text(R.id.ticket_address).isVisible = !ticket?.address.isNullOrBlank()
        if (ticket != null) {
            text(R.id.ticket_route).text = ticket.route.title
            text(R.id.ticket_address).text = ticket.address
            button(R.id.cancel_reservation).isEnabled = ticket.canCancel && model.canSubmit
            button(R.id.cancel_reservation).text = if (ticket.canCancel) getString(R.string.cancel_reservation) else "当前不可取消"
        } else {
            button(R.id.origin).text = model.route?.origin ?: getString(R.string.choose_campus)
            button(R.id.origin).contentDescription = model.route?.let { "从${it.origin}出发，点按切换至${it.destination}" } ?: "选择出发校区"
            button(R.id.origin).isEnabled = !model.busy && model.pending == null
            icon(R.id.switch_campus).isEnabled = button(R.id.origin).isEnabled
            text(R.id.destination).text = model.route?.destination ?: "待选择"
            button(R.id.reserve).apply {
                text = when {
                    model.loginRequired -> "登录"
                    model.pending != null -> "待确认"
                    else -> getString(R.string.reserve)
                }
                contentDescription = departure?.let(::bookingDescription) ?: text
                isEnabled = if (model.loginRequired) !model.busy else departure != null && model.canSubmit
                setOnClickListener { if (model.loginRequired) openPortal() else departure?.let(model::book) }
            }
        }
        renderQr(ticket, registration)
        if (key != shownKey || kind != shownKind) {
            if (showQr || shownKind == R.string.temporary_qr || shownKind == R.string.boarding_label) {
                findViewById<ScrollView>(R.id.scroll).scrollTo(0, 0)
            }
            enter(findViewById(if (shownKind == kind) R.id.departure_time else R.id.card))
            shownKey = key
            shownKind = kind
        }
        renderLater(if (showQr) model.departures else model.departures.drop(1))
    }

    private fun bookingDescription(trip: Departure) = getString(R.string.book_description,
        timeFormat.format(trip.at.atZone(CAMPUS_ZONE)), trip.route.title)

    private fun renderLater(trips: List<Departure>) {
        val list = findViewById<LinearLayout>(R.id.later_trips)
        if (trips != shownTrips) {
            shownTrips = trips
            list.removeAllViews()
            findViewById<View>(R.id.later_heading).isVisible = trips.isNotEmpty()
            text(R.id.later_count).text = getString(R.string.later_count, trips.size)
            trips.forEachIndexed { index, trip ->
                val row = layoutInflater.inflate(R.layout.later_trip, list, false)
                row.findViewById<TextView>(R.id.later_time).text = timeFormat.format(trip.at.atZone(CAMPUS_ZONE))
                row.findViewById<TextView>(R.id.later_route).text = trip.route.title
                row.findViewById<Button>(R.id.later_reserve).apply {
                    contentDescription = bookingDescription(trip)
                    setOnClickListener { model.book(trip) }
                }
                list.addView(row)
                enter(row, minOf(index + 1, 4) * 50L)
            }
        }
        for (index in 0 until list.childCount) list.getChildAt(index).findViewById<Button>(R.id.later_reserve).isEnabled = model.canSubmit
    }

    private fun enter(view: View, delay: Long = 0) {
        view.animate().cancel()
        view.alpha = 0f
        view.translationY = dp(14).toFloat()
        view.animate().alpha(1f).translationY(0f).setDuration(260).setStartDelay(delay).start()
    }

    private fun renderQr(ticket: Ticket?, registration: Registration?) {
        val payload = ticket?.code ?: registration?.code
        val image = findViewById<ImageView>(R.id.qr)
        val placeholder = text(R.id.qr_placeholder)
        if (payload != renderedCode) {
            image.setImageDrawable(null)
            renderedCode = null
            if (payload != null) {
                try {
                    image.setImageBitmap(qrBitmap(payload))
                    enter(image)
                    renderedCode = payload
                } catch (_: Exception) { placeholder.text = "乘车码无法显示，请打开官网" }
            }
        }
        placeholder.isVisible = renderedCode == null
        if (payload == null) placeholder.text = if (model.busy) getString(R.string.loading_qr) else "乘车码未加载\n请刷新或打开官网"
        image.contentDescription = registration?.let { "${it.key.route.title}，临时登记二维码" }
            ?: ticket?.let { "${it.label}，预约乘车二维码" }
    }

    private fun confirmCancellation() {
        val ticket = model.selected ?: return
        if (!ticket.canCancel || !model.canSubmit) return
        model.pause()
        val dialog = AlertDialog.Builder(this).setTitle("取消这班预约？")
            .setMessage("${ticket.route.title}\n${TRIP_FORMAT.format(ticket.at.atZone(CAMPUS_ZONE))} 发车\n\n确认后将释放此班次的预约。")
            .setNegativeButton("保留预约", null)
            .setPositiveButton("确认取消") { _, _ -> model.cancelConfirmed(ticket.detailId) }.create()
        dialog.setOnDismissListener {
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) model.resume()
        }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).requestFocus()
    }

    private fun showAccount() {
        AlertDialog.Builder(this).setTitle("北大账户")
            .setItems(arrayOf("在官网查看账户", "退出登录并清除本机乘车码")) { _, index ->
                if (index == 0) openPortal() else {
                    if (model.pending != null) {
                        AlertDialog.Builder(this).setMessage("上次操作结果尚未确认，请先刷新或在官网核实，再退出登录。")
                            .setPositiveButton("知道了", null).show()
                        return@setItems
                    }
                    model.pause()
                    CookieManager.getInstance().removeAllCookies {
                        CookieManager.getInstance().flush()
                        WebStorage.getInstance().deleteAllData()
                        model.clearForLogin()
                        if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) model.resume()
                    }
                }
            }.show()
    }

    private fun openPortal() {
        if (model.busy) return
        openingPortal = true
        startActivity(Intent(this, PortalActivity::class.java).putExtra("login", model.loginRequired))
    }

    private fun locate(askPermission: Boolean) {
        if (model.selected?.unexpired(model.clock.now()) == true || model.manualRoute || locationListener != null) return
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            val preferences = getSharedPreferences("location_permission", MODE_PRIVATE)
            if (askPermission && !preferences.getBoolean("asked", false)) {
                preferences.edit { putBoolean("asked", true) }
                permission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
            } else locationUnavailable()
            return
        }
        val boundaries = try { districts } catch (_: Exception) { return locationUnavailable() }
        fun accept(location: Location): Boolean {
            if (!location.hasAccuracy()) return false
            val age = Duration.ofNanos(SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos)
            val route = DistrictDetector.detect(GeoPoint(location.latitude, location.longitude), location.accuracy.toDouble(), age, boundaries) ?: return false
            stopLocation(); model.selectRoute(route, false)
            return true
        }
        val provider = LocationManager.NETWORK_PROVIDER
        try {
            if (!locationManager.isProviderEnabled(provider)) return locationUnavailable()
            if (locationManager.getLastKnownLocation(provider)?.let(::accept) == true) return
            val listener = LocationListenerCompat { accept(it) }
            locationListener = listener
            locationManager.requestLocationUpdates(provider, 1000, 0f, listener, Looper.getMainLooper())
            handler.postDelayed(locationTimeout, 10_000)
        } catch (_: SecurityException) { stopLocation(); locationUnavailable() }
        catch (_: IllegalArgumentException) { stopLocation(); locationUnavailable() }
    }

    private fun locationUnavailable() { button(R.id.origin).tooltipText = "定位不可用，点按选择出发校区" }

    private fun stopLocation() {
        handler.removeCallbacks(locationTimeout)
        locationListener?.let { locationManager.removeUpdates(it) }
        locationListener = null
    }
    private fun text(id: Int) = findViewById<TextView>(id)
    private fun button(id: Int) = findViewById<Button>(id)
    private fun icon(id: Int) = findViewById<ImageButton>(id)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun qrBitmap(payload: String): Bitmap {
        val size = 840
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size,
            mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M))
        val pixels = IntArray(size * size) { index -> if (matrix[index % size, index / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
    }
}
