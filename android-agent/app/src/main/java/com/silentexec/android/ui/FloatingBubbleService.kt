package com.silentexec.android.ui

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.silentexec.android.R
import kotlin.math.abs

class FloatingBubbleService : Service() {

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: View? = null
    private var flBubbleIcon: FrameLayout? = null
    private var cardMiniConsole: LinearLayout? = null
    private var llFloatingPill: LinearLayout? = null
    private var tvFloatingPillStatus: TextView? = null
    private var btnFloatingPillStop: Button? = null
    private var llFloatingPillConfirmActions: View? = null
    private var btnFloatingPillAllow: Button? = null
    private var btnFloatingPillDeny: Button? = null
    private var etFloatingCommand: EditText? = null
    private var tvFloatingModeBadge: TextView? = null
    private var windowParams: WindowManager.LayoutParams? = null

    private var onStopCallback: (() -> Unit)? = null
    private var onConfirmDecisionCallback: ((Boolean) -> Unit)? = null

    companion object {
        private const val CHANNEL_ID = "silentexec_overlay_channel"
        private const val NOTIFICATION_ID = 4102
        private var instance: FloatingBubbleService? = null

        fun isRunning(): Boolean = instance != null

        fun start(context: Context) {
            if (Settings.canDrawOverlays(context)) {
                val intent = Intent(context, FloatingBubbleService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingBubbleService::class.java)
            context.stopService(intent)
        }

        fun updateProgress(text: String, onStop: (() -> Unit)? = null) {
            instance?.showProgress(text, onStop)
        }

        fun showConfirmation(text: String, onDecision: (Boolean) -> Unit) {
            instance?.showPillConfirmation(text, onDecision)
        }

        fun hideConfirmation() {
            instance?.hidePillConfirmation()
        }

        fun setAppForeground(inForeground: Boolean) {
            instance?.applyForegroundState(inForeground)
        }

        fun setMomentarilyInvisible(invisible: Boolean) {
            instance?.applyMomentaryInvisibility(invisible)
        }

        fun resetToBubble() {
            instance?.showBubble()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        ensureForegroundNotification()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }

        initOverlayView()
    }

    private fun ensureForegroundNotification() {
        val appearance = OverlayPresentation.visualContext(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    appearance.getString(R.string.overlay_channel),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = appearance.getString(R.string.overlay_channel_description)
                }
                nm.createNotificationChannel(channel)
            }
            val notification = Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(appearance.getString(R.string.app_name))
                .setContentText(appearance.getString(R.string.overlay_notification_active))
                .setSmallIcon(R.mipmap.ic_launcher)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initOverlayView() {
        val inflater = LayoutInflater.from(OverlayPresentation.visualContext(this))
        val view = inflater.inflate(R.layout.layout_floating_bubble, null)
        rootView = view

        flBubbleIcon = view.findViewById(R.id.flBubbleIcon)
        cardMiniConsole = view.findViewById(R.id.cardMiniConsole)
        llFloatingPill = view.findViewById(R.id.llFloatingPill)
        tvFloatingPillStatus = view.findViewById(R.id.tvFloatingPillStatus)
        btnFloatingPillStop = view.findViewById(R.id.btnFloatingPillStop)
        llFloatingPillConfirmActions = view.findViewById(R.id.llFloatingPillConfirmActions)
        btnFloatingPillAllow = view.findViewById(R.id.btnFloatingPillAllow)
        btnFloatingPillDeny = view.findViewById(R.id.btnFloatingPillDeny)
        etFloatingCommand = view.findViewById(R.id.etFloatingCommand)
        tvFloatingModeBadge = view.findViewById(R.id.tvFloatingModeBadge)

        val btnClose = view.findViewById<TextView>(R.id.btnFloatingClose)
        val btnExecute = view.findViewById<Button>(R.id.btnFloatingExecute)
        val btnMic = view.findViewById<Button>(R.id.btnFloatingMic)

        btnClose.setOnClickListener {
            showBubble()
        }

        btnExecute.setOnClickListener {
            val cmd = etFloatingCommand?.text?.toString()?.trim().orEmpty()
            if (cmd.isNotEmpty() && dispatchCommand(cmd)) {
                etFloatingCommand?.text?.clear()
                showProgress(cmd, null)
            }
        }

        btnMic.setOnClickListener {
            showBubble()
            val intent = Intent(this, MainActivity::class.java).apply {
                action = MainActivity.ACTION_TRIGGER_MIC
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
        }

        btnFloatingPillStop?.setOnClickListener {
            onConfirmDecisionCallback?.invoke(false)
            onConfirmDecisionCallback = null
            onStopCallback?.invoke()
            MainActivity.activeInstance?.cancelAgentLoop()
            showBubble()
        }

        btnFloatingPillAllow?.setOnClickListener {
            val cb = onConfirmDecisionCallback
            onConfirmDecisionCallback = null
            llFloatingPillConfirmActions?.visibility = View.GONE
            cb?.invoke(true)
        }

        btnFloatingPillDeny?.setOnClickListener {
            val cb = onConfirmDecisionCallback
            onConfirmDecisionCallback = null
            llFloatingPillConfirmActions?.visibility = View.GONE
            cb?.invoke(false)
        }

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 40
            y = 200
        }
        windowParams = params

        OverlayPresentation.refresh(view, this)
        setupDraggable(flBubbleIcon!!, params)

        try {
            windowManager.addView(view, params)
            showBubble()
        } catch (_: Exception) {
            stopSelf()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggable(view: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isClick = false
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        view.setOnClickListener { showConsole() }

        view.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isClick = true
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = OverlayPresentation.horizontalDelta((event.rawX - initialTouchX).toInt(), view.layoutDirection == View.LAYOUT_DIRECTION_RTL)
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > slop || abs(dy) > slop) {
                        isClick = false
                    }
                    params.x = OverlayPresentation.clampStartOffset(initialX + dx, resources.displayMetrics.widthPixels, view.width, 0)
                    params.y = initialY + dy
                    try {
                        windowManager.updateViewLayout(rootView, params)
                    } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (isClick) {
                        view.performClick()
                    } else {
                        val screenWidth = resources.displayMetrics.widthPixels
                        val margin = OverlayPresentation.dp(12, resources.displayMetrics.density)
                        val bubbleWidth = flBubbleIcon?.width?.takeIf { it > 0 } ?: OverlayPresentation.dp(48, resources.displayMetrics.density)
                        val targetX = if (params.x + bubbleWidth / 2 > screenWidth / 2) {
                            OverlayPresentation.clampStartOffset(screenWidth - bubbleWidth, screenWidth, bubbleWidth, margin)
                        } else {
                            OverlayPresentation.clampStartOffset(0, screenWidth, bubbleWidth, margin)
                        }
                        val animator = android.animation.ValueAnimator.ofInt(params.x, targetX)
                        animator.duration = 200
                        animator.addUpdateListener { anim ->
                            params.x = anim.animatedValue as Int
                            try {
                                windowManager.updateViewLayout(rootView, params)
                            } catch (_: Exception) {}
                        }
                        animator.start()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun showBubble() {
        mainHandler.post {
            rootView?.let { OverlayPresentation.refresh(it, this) }
            flBubbleIcon?.visibility = View.VISIBLE
            cardMiniConsole?.visibility = View.GONE
            llFloatingPill?.visibility = View.GONE
            setFocusable(false)
        }
    }

    private fun showConsole() {
        mainHandler.post {
            rootView?.let { OverlayPresentation.refresh(it, this) }
            tvFloatingModeBadge?.text = OverlayPresentation.modeLabel(this)
            flBubbleIcon?.visibility = View.GONE
            cardMiniConsole?.visibility = View.VISIBLE
            llFloatingPill?.visibility = View.GONE
            setFocusable(true)
        }
    }

    @Volatile
    private var isAppInForeground: Boolean = true

    private fun isSelfForeground(): Boolean {
        if (isAppInForeground) return true
        val pkg = com.silentexec.android.exec.SilentExecAccessibilityService.get()?.activePackageName().orEmpty()
        return pkg == packageName || pkg == "com.silentexec.android" || pkg == "com.silentexec.android.debug"
    }

    private fun applyForegroundState(inForeground: Boolean) {
        isAppInForeground = inForeground
        mainHandler.post {
            rootView?.let { OverlayPresentation.refresh(it, this) }
            if (inForeground) {
                llFloatingPill?.visibility = View.GONE
            }
        }
    }

    private fun applyMomentaryInvisibility(invisible: Boolean) {
        mainHandler.post {
            val view = rootView ?: return@post
            val params = windowParams ?: return@post
            view.alpha = if (invisible) 0f else 1f
            params.flags = if (invisible) {
                params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Exception) {}
        }
    }

    fun showProgress(text: String, onStop: (() -> Unit)?) {
        mainHandler.post {
            onStopCallback = onStop
            onConfirmDecisionCallback = null
            flBubbleIcon?.visibility = View.GONE
            cardMiniConsole?.visibility = View.GONE
            llFloatingPill?.visibility = if (isSelfForeground()) View.GONE else View.VISIBLE
            llFloatingPillConfirmActions?.visibility = View.GONE
            rootView?.let { OverlayPresentation.refresh(it, this) }
            OverlayPresentation.showStatus(tvFloatingPillStatus, this, text, confirmation = false)
            setFocusable(false)
        }
    }

    fun showPillConfirmation(text: String, onDecision: (Boolean) -> Unit) {
        mainHandler.post {
            onConfirmDecisionCallback = onDecision
            flBubbleIcon?.visibility = View.GONE
            cardMiniConsole?.visibility = View.GONE
            llFloatingPill?.visibility = if (isSelfForeground()) View.GONE else View.VISIBLE
            llFloatingPillConfirmActions?.visibility = View.VISIBLE
            rootView?.let { OverlayPresentation.refresh(it, this) }
            OverlayPresentation.showStatus(tvFloatingPillStatus, this, text, confirmation = true)
            setFocusable(false)
        }
    }

    fun hidePillConfirmation() {
        mainHandler.post {
            onConfirmDecisionCallback = null
            llFloatingPillConfirmActions?.visibility = View.GONE
        }
    }

    private fun setFocusable(focusable: Boolean) {
        val params = windowParams ?: return
        val metrics = resources.displayMetrics
        val active = listOf(cardMiniConsole, llFloatingPill, flBubbleIcon)
            .firstOrNull { it?.visibility == View.VISIBLE }
        val width = active?.layoutParams?.width?.takeIf { it > 0 }
            ?: OverlayPresentation.dp(48, metrics.density)
        params.x = OverlayPresentation.clampStartOffset(
            params.x, metrics.widthPixels, width, OverlayPresentation.dp(12, metrics.density)
        )
        if (focusable) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        try {
            windowManager.updateViewLayout(rootView, params)
        } catch (_: Exception) {}
    }

    private fun dispatchCommand(command: String): Boolean {
        // Execute button callbacks and Activity admission both run on the main thread.
        MainActivity.activeInstance?.let { return it.tryStartFloatingAgentGoal(command) }
        val intent = Intent(this, MainActivity::class.java).apply {
            action = MainActivity.ACTION_EXECUTE_COMMAND
            putExtra(MainActivity.EXTRA_COMMAND, command)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(intent)
        // Release overlay focus so the editable Activity draft is reachable.
        showBubble()
        return false // Opening an editable draft is not starting an Agent run.
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        rootView?.let { OverlayPresentation.refresh(it, this) }
        if (cardMiniConsole?.visibility == View.VISIBLE) {
            tvFloatingModeBadge?.text = OverlayPresentation.modeLabel(this)
        }
        setFocusable(cardMiniConsole?.visibility == View.VISIBLE)
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        rootView?.let { view ->
            try {
                windowManager.removeView(view)
            } catch (_: Exception) {}
        }
        rootView = null
    }
}
