package com.github.digitallyrefined.androidipcamera.activities

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.github.digitallyrefined.androidipcamera.R
import com.github.digitallyrefined.androidipcamera.StreamingService
import com.github.digitallyrefined.androidipcamera.databinding.ActivityMainBinding
import com.github.digitallyrefined.androidipcamera.helpers.ListenInterface
import com.github.digitallyrefined.androidipcamera.helpers.RtspServer
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelConfig
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelController
import com.github.digitallyrefined.androidipcamera.opentunnel.OpenTunnelStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private lateinit var viewBinding: ActivityMainBinding
    private var streamingService: StreamingService? = null
    private var isBound = false
    private var hasRequestedPermissions = false
    private var userHiddenPreview = false
    private lateinit var noClientMessage: TextView
    private lateinit var openTunnelText: TextView
    private lateinit var temperatureText: TextView
    private lateinit var zoomControlContainer: View
    private lateinit var zoomLabel: TextView
    private lateinit var zoomSeekBar: SeekBar
    private val zoomHandler = Handler(Looper.getMainLooper())
    private var pendingZoomValue = 10
    private val zoomSendRunnable = Runnable {
        sendZoomToServiceNow(pendingZoomValue)
    }
    private var openTunnelPollJob: Job? = null
    private var temperaturePollJob: Job? = null
    private lateinit var backGestureCallback: OnBackPressedCallback
    private var isFullscreen = false
    private lateinit var launchSplash: View
    private lateinit var launchSplashTitle: TextView

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(className: ComponentName, service: IBinder) {
            val binder = service as StreamingService.LocalBinder
            streamingService = binder.getService()
            isBound = true

            // Connect UI listeners
            streamingService?.onClientConnected = {
                runOnUiThread {
                    showNoClientMessage(false)
                }
            }
            streamingService?.onClientDisconnected = {
                runOnUiThread {
                    val hasClients = streamingService?.hasActiveClients() == true
                    showNoClientMessage(!hasClients)
                }
            }
            streamingService?.onLog = { message ->
                Log.i(TAG, "Service: $message")
            }

            // The service may have been restarted in the background (where Android does not
            // allow camera/microphone foreground service types). The activity is now in the
            // foreground, so retry the types before starting the server and camera.
            streamingService?.ensureForegroundTypes(force = true)

            // Initialize Server
            streamingService?.startStreamingServer()

            // Check current status
            val hasClients = streamingService?.hasActiveClients() == true

            // Set Preview if needed
            if (!userHiddenPreview) {
                if (hasClients) {
                    streamingService?.setPreviewSurface(null)
                } else {
                    streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
                }
            }

            showNoClientMessage(!hasClients)
            updateOpenTunnelText()
        }

        override fun onServiceDisconnected(arg0: ComponentName) {
            isBound = false
            streamingService = null
        }
    }

    private val cameraRestartReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.github.digitallyrefined.androidipcamera.RESTART_CAMERA") {
                if (allPermissionsGranted() && isBound) {
                    // Trigger camera restart in service by re-setting preview or calling explicit method
                    // For now, re-setting preview triggers restart in service if camera was running
                    if (!userHiddenPreview) {
                        val hasClients = streamingService?.hasActiveClients() == true
                        if (hasClients) {
                            streamingService?.setPreviewSurface(null)
                        } else {
                            streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
                        }
                    }
                }
            }
        }
    }

    private val closeAppReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == "com.github.digitallyrefined.androidipcamera.CLOSE_APP") {
                finishAndRemoveTask()
            }
        }
    }

    @SuppressLint("SetTextI18n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Black window background so the system bar inset padding and the preview
        // surface never flash the light theme colour behind them.
        window.setBackgroundDrawableResource(android.R.color.black)

        // Initialize view binding first
        viewBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(viewBinding.root)
        launchSplash = findViewById(R.id.launchSplash)
        launchSplashTitle = findViewById(R.id.launchSplashTitle)
        startLaunchSplashAnimation()
        noClientMessage = findViewById(R.id.noClientMessage)
        openTunnelText = findViewById(R.id.openTunnelText)
        temperatureText = findViewById(R.id.temperatureText)
        zoomControlContainer = findViewById(R.id.zoomControlContainer)
        zoomLabel = findViewById(R.id.zoomLabel)
        zoomSeekBar = findViewById(R.id.zoomSeekBar)
        setupZoomControl()

        backGestureCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                hideShowPreview()
            }
        }
        onBackPressedDispatcher.addCallback(this, backGestureCallback)

        // Draw behind the system bars and apply the bar insets as padding ourselves. This
        // keeps the buttons clear of the status bar on start (and on Android 15+, where
        // edge-to-edge is enforced) while still allowing true fullscreen in black screen mode.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBarInsets()

        supportActionBar?.hide()

        // Start with the system bars visible; fullscreen is only entered for the black
        // screen (hidden preview) mode.
        setFullscreen(false)

        if (!allPermissionsGranted() && !hasRequestedPermissions) {
            hasRequestedPermissions = true
            val toRequest = (REQUIRED_PERMISSIONS + OPTIONAL_PERMISSIONS).distinct().toTypedArray()
            ActivityCompat.requestPermissions(this, toRequest, REQUEST_CODE_PERMISSIONS)
        } else if (allPermissionsGranted()) {
            startService()
        } else {
            finish()
        }

        ContextCompat.registerReceiver(this, cameraRestartReceiver, IntentFilter("com.github.digitallyrefined.androidipcamera.RESTART_CAMERA"), ContextCompat.RECEIVER_NOT_EXPORTED)
        ContextCompat.registerReceiver(this, closeAppReceiver, IntentFilter("com.github.digitallyrefined.androidipcamera.CLOSE_APP"), ContextCompat.RECEIVER_NOT_EXPORTED)

        showNoClientMessage(true)
        updateIpAddressText()

        findViewById<ImageButton>(R.id.torchButton).setOnClickListener {
            toggleTorch()
        }

        findViewById<ImageButton>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }

        findViewById<ImageButton>(R.id.hidePreviewButton).setOnClickListener {
            hideShowPreview()
        }

        findViewById<ImageButton>(R.id.exitButton).setOnClickListener {
            exitApp()
        }
    }

    private fun toggleTorch() {
        val intent = Intent(this, StreamingService::class.java).apply {
            action = StreamingService.ACTION_TOGGLE_TORCH
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun startService() {
        val intent = Intent(this, StreamingService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onResume() {
        super.onResume()
        if (isBound && !userHiddenPreview) {
            val hasClients = streamingService?.hasActiveClients() == true
            if (hasClients) {
                streamingService?.setPreviewSurface(null)
            } else {
                streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
            }
        }
        // Refresh the IP address text in case the port was changed in settings
        updateIpAddressText()
        updateOpenTunnelText()
        startOpenTunnelPolling()
        startTemperaturePolling()
        checkNotificationChannelEnabled()
        // Re-apply the bar visibility: a returning activity or dialog may have restored them.
        setFullscreen(userHiddenPreview)
    }

    /**
     * Pads the root layout by the system bar insets while they are visible. In fullscreen
     * mode the padding is removed so the camera preview and black screen fill the display.
     */
    private fun applySystemBarInsets() {
        // The splash overlay must remain edge-to-edge. Apply system-bar padding only
        // to the camera/control content underneath it.
        val content = viewBinding.root.getChildAt(0)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            if (isFullscreen) {
                view.setPadding(0, 0, 0, 0)
            } else {
                // Include the cutout so the buttons clear a notch in landscape too.
                val bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
                )
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }
        ViewCompat.requestApplyInsets(viewBinding.root)
    }

    /**
     * Minimal branded launch screen: the PasCam IP name appears elegantly for about
     * three seconds, then fades away to reveal the camera application underneath.
     */
    private fun startLaunchSplashAnimation() {
        launchSplash.alpha = 1f
        launchSplashTitle.alpha = 0f
        launchSplashTitle.translationY = 18f

        launchSplashTitle.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(650L)
            .start()

        launchSplash.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            launchSplash.animate()
                .alpha(0f)
                .setDuration(500L)
                .withEndAction {
                    launchSplash.visibility = View.GONE
                }
                .start()
        }, 2500L)
    }

    /**
     * Shows or hides the status and navigation bars. Hiding uses the transient-by-swipe
     * behaviour so a user can still reveal the system bars if they need them.
     */
    private fun setFullscreen(enabled: Boolean) {
        isFullscreen = enabled
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        // White icons on the app's black background regardless of the system theme.
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        if (enabled) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(viewBinding.root)
    }

    private fun updateIpAddressText() {
        val ipAddressText = findViewById<TextView>(R.id.ipAddressText)
        val ipAddress = getLocalIpAddress()
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val tlsEnabled = prefs.getBoolean("tls_enabled", true)
        val protocol = if (tlsEnabled) "https" else "http"
        val rtspProtocol = if (tlsEnabled) "rtsps" else "rtsp"
        val port = prefs.getString("server_port", "4444")?.toIntOrNull() ?: 4444
        val rtspPort = prefs.getString(RtspServer.PREF_PORT, null)?.toIntOrNull() ?: RtspServer.DEFAULT_PORT
        val rtspEnabled = prefs.getBoolean(RtspServer.PREF_ENABLED, false)
        val onvifPort = prefs.getString("onvif_port", null)?.toIntOrNull() ?: 8000
        val rtspUrls = if (rtspEnabled) {
            "\n$rtspProtocol://$ipAddress:$rtspPort${RtspServer.PATH} (& ${RtspServer.SUB_PATH})" +
                "\nONVIF $protocol://$ipAddress:$onvifPort"
        } else {
            ""
        }
        ipAddressText.text = getString(R.string.stream_urls, protocol, ipAddress, port, rtspUrls)
    }

    private fun startOpenTunnelPolling() {
        openTunnelPollJob?.cancel()
        openTunnelPollJob = lifecycleScope.launch {
            while (isActive) {
                updateOpenTunnelText()
                delay(1_000)
            }
        }
    }

    private fun setupZoomControl() {
        zoomSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val value = progress.coerceAtLeast(100)
                zoomLabel.text = String.format(java.util.Locale.US, "ZOOM %.2fx", value / 100f)
                if (fromUser) queueZoomToService(value)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                queueZoomToService(seekBar?.progress ?: pendingZoomValue, immediate = true)
            }
        })
    }

    private fun queueZoomToService(value: Int, immediate: Boolean = false) {
        pendingZoomValue = value.coerceIn(100, zoomSeekBar.max)
        zoomHandler.removeCallbacks(zoomSendRunnable)
        if (immediate) {
            sendZoomToServiceNow(pendingZoomValue)
        } else {
            // Coalesce rapid SeekBar callbacks to roughly one camera command per frame.
            zoomHandler.postDelayed(zoomSendRunnable, 16L)
        }
    }

    private fun sendZoomToServiceNow(value: Int) {
        val ratio = value.coerceIn(100, zoomSeekBar.max) / 100f
        if (isBound && streamingService != null) {
            streamingService?.setLiveZoom(ratio)
            return
        }

        val intent = Intent(this, StreamingService::class.java).apply {
            action = StreamingService.ACTION_UPDATE_IMAGE_SETTINGS
            putExtra(StreamingService.EXTRA_IMAGE_SETTING, "zoom")
            putExtra(StreamingService.EXTRA_IMAGE_INT, value.coerceIn(100, zoomSeekBar.max))
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun updateZoomControl() {
        if (!::zoomSeekBar.isInitialized || !::zoomControlContainer.isInitialized) return
        if (userHiddenPreview) {
            zoomControlContainer.visibility = View.GONE
            return
        }

        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val cameraId = prefs.getString("camera_id", null)
        val maxZoom = try {
            val manager = getSystemService(CameraManager::class.java)
            val id = cameraId ?: manager.cameraIdList.firstOrNull()
            val characteristics = id?.let { manager.getCameraCharacteristics(it) }
            val deviceMax = characteristics?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            (deviceMax * 10f).roundToInt().coerceIn(10, 100)
        } catch (_: Exception) {
            100
        }

        zoomSeekBar.max = (maxZoom / 10f * 100f).roundToInt().coerceIn(100, 1000)

        val stored = cameraId?.let { prefs.getString("zoom_$it", null)?.toFloatOrNull() } ?: 1f
        val value = (stored * 100f).roundToInt().coerceIn(100, zoomSeekBar.max)
        zoomSeekBar.progress = value
        zoomLabel.text = String.format(java.util.Locale.US, "ZOOM %.1fx", value / 100f)
        zoomControlContainer.visibility = View.VISIBLE
    }

    private fun startTemperaturePolling() {
        temperaturePollJob?.cancel()
        temperaturePollJob = lifecycleScope.launch {
            while (isActive) {
                updateTemperatureText()
                delay(5_000L)
            }
        }
    }

    @SuppressLint("SetTextI18n")
    private fun updateTemperatureText() {
        if (!::temperatureText.isInitialized) return

        val temperature = com.github.digitallyrefined.androidipcamera.helpers.DeviceStatus.temperatureC(this)
        if (temperature == null) {
            temperatureText.visibility = View.GONE
            return
        }

        val rounded = temperature.roundToInt()
        temperatureText.text = "🌡 $rounded°C"
        temperatureText.visibility = if (userHiddenPreview) View.GONE else View.VISIBLE

        val background = when {
            rounded >= 50 -> R.drawable.pascam_temperature_critical
            rounded >= 45 -> R.drawable.pascam_temperature_warning
            else -> R.drawable.pascam_temperature_normal
        }
        temperatureText.setBackgroundResource(background)
    }

    /**
     * The OpenTunnel line under the local URLs:
     *  - no identity yet: the setup hint, replaced by live progress after the first tap
     *  - registered and connected: the public HTTPS URL, tap to share
     *  - registered and connecting/reconnecting/failed: one line of status
     */
    private fun updateOpenTunnelText() {
        if (!::openTunnelText.isInitialized) return
        if (!OpenTunnelConfig.isEnabled(this)) {
            openTunnelText.visibility = View.GONE
            openTunnelText.setOnClickListener(null)
            openTunnelText.isClickable = false
            return
        }
        val prefs = PreferenceManager.getDefaultSharedPreferences(this)
        val tapped = prefs.getBoolean(OpenTunnelConfig.PREF_TAPPED, false)
        val status = if (isBound) {
            streamingService?.openTunnelStatus() ?: OpenTunnelController.status(this)
        } else {
            OpenTunnelController.status(this)
        }

        val text: String?
        var openUrl: String? = null
        var connect = false
        var setup = false
        when {
            status.connected && !status.url.isNullOrBlank() -> {
                text = status.url
                openUrl = status.url
            }
            status.registered && (status.busy || status.state == OpenTunnelStatus.STATE_STOPPED) -> {
                text = status.progressText()
                connect = !status.busy
            }
            !status.registered && tapped -> {
                text = status.progressText()
                // A failed or interrupted registration can be retried by tapping.
                setup = !status.busy
            }
            !status.registered -> {
                text = "Toque para configurar o acesso remoto opcional"
                setup = true
            }
            else -> {
                // Registered but idle: nothing useful to show until it is connected.
                text = null
            }
        }

        if (text.isNullOrBlank()) {
            openTunnelText.visibility = View.GONE
            openTunnelText.setOnClickListener(null)
            openTunnelText.isClickable = false
            return
        }

        openTunnelText.text = text
        openTunnelText.visibility = if (userHiddenPreview) View.GONE else View.VISIBLE
        val urlToOpen = openUrl
        if (urlToOpen != null || connect || setup) {
            openTunnelText.setOnClickListener(
                if (urlToOpen != null) View.OnClickListener {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, urlToOpen)
                    }
                    try {
                        startActivity(Intent.createChooser(send, "Compartilhar URL do túnel"))
                    } catch (e: Exception) {
                        Toast.makeText(this, "Não foi possível compartilhar $urlToOpen", Toast.LENGTH_SHORT).show()
                    }
                } else View.OnClickListener { onOpenTunnelTapped() }
            )
        } else {
            openTunnelText.setOnClickListener(null)
            openTunnelText.isClickable = false
        }
    }

    private fun onOpenTunnelTapped() {
        if (!OpenTunnelConfig.isEnabled(this)) return
        val problem = OpenTunnelConfig.credentialsProblem(this)
        if (problem != null) {
            Toast.makeText(this, problem, Toast.LENGTH_LONG).show()
            startActivity(Intent(this, SettingsActivity::class.java))
            return
        }
        if (!OpenTunnelController.isAvailable) {
            Toast.makeText(
                this,
                OpenTunnelController.unavailableReason ?: "OpenTunnel não está disponível nesta versão",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        PreferenceManager.getDefaultSharedPreferences(this).edit {
            putBoolean(OpenTunnelConfig.PREF_TAPPED, true)
        }

        val status = if (isBound) {
            streamingService?.openTunnelStatus() ?: OpenTunnelController.status(this)
        } else {
            OpenTunnelController.status(this)
        }
        val action = if (status.registered) {
            StreamingService.ACTION_OPEN_TUNNEL_CONNECT
        } else {
            StreamingService.ACTION_OPEN_TUNNEL_REGISTER
        }
        if (isBound && streamingService != null) {
            if (status.registered) streamingService?.connectOpenTunnel()
            else streamingService?.registerOpenTunnel()
        } else {
            startService(Intent(this, StreamingService::class.java).setAction(action))
        }
        updateOpenTunnelText()
    }

    private fun checkNotificationChannelEnabled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            val channel = manager.getNotificationChannel("streaming_service_channel")
            if (channel != null && channel.importance == android.app.NotificationManager.IMPORTANCE_NONE) {
                Toast.makeText(this, "A permissão de notificações é necessária para o funcionamento do servidor da câmera", Toast.LENGTH_LONG).show()
                exitApp()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        openTunnelPollJob?.cancel()
        openTunnelPollJob = null
        temperaturePollJob?.cancel()
        temperaturePollJob = null
        if (isBound) {
            streamingService?.setPreviewSurface(null)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        openTunnelPollJob?.cancel()
        openTunnelPollJob = null
        if (isBound) {
            unbindService(connection)
            isBound = false
        }
        unregisterReceiver(cameraRestartReceiver)
        unregisterReceiver(closeAppReceiver)
    }

    public fun exitApp() {
        val stopIntent = Intent(this, StreamingService::class.java).apply {
            action = StreamingService.ACTION_STOP_SERVICE
        }
        startService(stopIntent)

        try {
            unbindService(connection)
        } catch (e: IllegalArgumentException) {
            // Ignore if not bound
        }
        isBound = false
        streamingService = null
        val intent = Intent(this, StreamingService::class.java)
        stopService(intent)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (allPermissionsGranted()) {
                if (!hasAudioPermission()) {
                    Toast.makeText(this, "Permissão do microfone negada; transmissão de áudio desativada", Toast.LENGTH_LONG).show()
                }
                if (!hasLocationPermission()) {
                    Toast.makeText(this, "Permissão de localização negada; modo noturno automático desativado", Toast.LENGTH_LONG).show()
                }
                startService()
            } else {
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Permissões necessárias")
                    .setMessage("As permissões da câmera e das notificações são necessárias para o funcionamento do servidor da câmera. Ative-as nas configurações do aplicativo.")
                    .setPositiveButton("Configurações") { _, _ ->
                        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = android.net.Uri.fromParts("package", packageName, null)
                        }
                        startActivity(intent)
                    }
                    .setOnCancelListener {
                        exitApp()
                    }
                    .show()
            }
        }

        checkNotificationChannelEnabled()
    }

    private fun getLocalIpAddress(): String {
        ListenInterface.specificIpv4(this)?.let { return it }
        try {
            NetworkInterface.getNetworkInterfaces().toList().forEach { networkInterface ->
                networkInterface.inetAddresses.toList().forEach { address ->
                    if (!address.isLoopbackAddress && address is Inet4Address) {
                        return address.hostAddress ?: "desconhecido"
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return "unknown"
    }

    private fun hideShowPreview() {
        val viewFinder = viewBinding.viewFinder
        val rootView = viewBinding.root
        val ipAddressText = findViewById<TextView>(R.id.ipAddressText)
        val urlBar = findViewById<View>(R.id.urlBar)
        val settingsButton = findViewById<ImageButton>(R.id.settingsButton)
        val hidePreviewButton = findViewById<ImageButton>(R.id.hidePreviewButton)
        val exitButton = findViewById<ImageButton>(R.id.exitButton)

        if (!userHiddenPreview) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            setFullscreen(true)

            viewFinder.visibility = View.INVISIBLE
            ipAddressText.visibility = View.GONE
            urlBar.visibility = View.GONE
            settingsButton.visibility = View.GONE
            noClientMessage.visibility = View.GONE
            temperatureText.visibility = View.GONE
            zoomControlContainer.visibility = View.GONE
            hidePreviewButton.visibility = View.GONE
            exitButton.visibility = View.GONE
            rootView.setBackgroundColor(android.graphics.Color.BLACK)
            userHiddenPreview = true
            backGestureCallback.isEnabled = true

            if (isBound) {
                streamingService?.setPreviewSurface(null)
            }

            runOnUiThread {
                Toast.makeText(this, "Tela preta; deslize para voltar e sair", Toast.LENGTH_SHORT).show()
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

            setFullscreen(false)

            ipAddressText.visibility = View.VISIBLE
            urlBar.visibility = View.VISIBLE
            settingsButton.visibility = View.VISIBLE
            hidePreviewButton.visibility = View.VISIBLE
            exitButton.visibility = View.VISIBLE
            updateOpenTunnelText()
            updateTemperatureText()
            updateZoomControl()

            val hasClients = streamingService?.hasActiveClients() == true

            viewFinder.visibility = if (hasClients) View.INVISIBLE else View.VISIBLE
            noClientMessage.visibility = if (hasClients) View.VISIBLE else View.GONE
            noClientMessage.text = if (hasClients) getString(R.string.streaming_active) else ""
            rootView.setBackgroundColor(if (hasClients) android.graphics.Color.BLACK else android.graphics.Color.TRANSPARENT)

            userHiddenPreview = false
            backGestureCallback.isEnabled = false

            if (isBound) {
                if (hasClients) {
                    streamingService?.setPreviewSurface(null)
                } else {
                    streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
                }
            }
        }
    }

    private fun showNoClientMessage(show: Boolean) {
        val rootView = viewBinding.root
        if (show) {
            noClientMessage.visibility = View.GONE
            if (!userHiddenPreview) {
                viewBinding.viewFinder.visibility = View.VISIBLE
                rootView.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            }
            if (isBound) {
                streamingService?.setPreviewSurface(viewBinding.viewFinder.surfaceProvider)
            }
        } else {
            noClientMessage.text = getString(R.string.streaming_active)
            noClientMessage.visibility = if (!userHiddenPreview) View.VISIBLE else View.GONE
            viewBinding.viewFinder.visibility = View.INVISIBLE
            rootView.setBackgroundColor(android.graphics.Color.BLACK)
        }
    }

    private fun allPermissionsGranted() = REQUIRED_PERMISSIONS.all {
        ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
    }
    private fun hasAudioPermission() =
        ContextCompat.checkSelfPermission(baseContext, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun hasLocationPermission() =
        ContextCompat.checkSelfPermission(baseContext, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(baseContext, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "MainActivity"
        private const val REQUEST_CODE_PERMISSIONS = 10
        private val REQUIRED_PERMISSIONS = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.POST_NOTIFICATIONS
            )
            // WRITE_EXTERNAL_STORAGE is required on API 24-28 for the legacy
            // local MP4 recording path (scoped storage / MediaStore used on 29+).
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.READ_EXTERNAL_STORAGE
            )
            else -> arrayOf(
                Manifest.permission.CAMERA,
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        }
        private val OPTIONAL_PERMISSIONS = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.NEARBY_WIFI_DEVICES,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        } else {
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            )
        }
    }
}
