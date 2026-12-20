package com.example.ggswidget

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.preference.PreferenceManager
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class WalltakerWebSocketService : Service() {
    private val client = OkHttpClient.Builder()
        .pingInterval(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    // Subscription and retry state is confined to the main thread.
    private val subscriptions = mutableMapOf<Int, LinkSubscription>()
    private val reconnectTasks = mutableMapOf<Int, Runnable>()
    private val reconnectAttempts = mutableMapOf<Int, Int>()
    private val rejectedWidgets = mutableSetOf<Int>()
    private val settingsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == WalltakerSettings.API_KEY_KEY || key == null) {
                syncSubscriptions(forceReconnect = true)
            }
        }
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var connectivityManager: ConnectivityManager
    private var currentNetwork: Network? = null
    private var serviceStopping = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post {
                if (!serviceStopping && currentNetwork != network) {
                    currentNetwork = network
                    Log.d(TAG, "Network available; reconnecting widgets")
                    syncSubscriptions(forceReconnect = true)
                }
            }
        }

        override fun onLost(network: Network) {
            handler.post {
                if (!serviceStopping && currentNetwork == network) {
                    currentNetwork = null
                    Log.d(TAG, "Network lost; waiting for connectivity")
                    closeAllSubscriptions()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundNotification()
        runningService = this
        notificationManager(this).cancel(RECONNECT_NOTIFICATION_ID)
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        currentNetwork = connectivityManager.activeNetwork
        connectivityManager.registerDefaultNetworkCallback(networkCallback)
        PreferenceManager.getDefaultSharedPreferences(this)
            .registerOnSharedPreferenceChangeListener(settingsListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        syncSubscriptions(forceReconnect = intent?.action == ACTION_RECONNECT)
        return START_STICKY
    }

    override fun onDestroy() {
        serviceStopping = true
        if (runningService === this) {
            runningService = null
        }
        connectivityManager.unregisterNetworkCallback(networkCallback)
        handler.removeCallbacksAndMessages(null)
        closeAllSubscriptions()
        client.dispatcher.cancelAll()
        GifWidgetAnimator.stopAll()
        VideoWidgetAnimator.stopAll()
        client.dispatcher.executorService.shutdown()
        PreferenceManager.getDefaultSharedPreferences(this)
            .unregisterOnSharedPreferenceChangeListener(settingsListener)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun syncSubscriptions(forceReconnect: Boolean = false) {
        if (serviceStopping) return

        val appWidgetIds = configuredWidgetIds(this).toSet()
        if (rejectedWidgets.retainAll(appWidgetIds)) {
            updateConnectionNotification()
        }
        if (appWidgetIds.isEmpty()) {
            closeAllSubscriptions()
            stopSelf()
            return
        }

        if (forceReconnect) {
            closeAllSubscriptions()
        }
        (subscriptions.keys + reconnectTasks.keys)
            .filter { it !in appWidgetIds }
            .forEach { closeSubscription(it) }

        appWidgetIds.forEach { appWidgetId ->
            ImageLookup.setImage(this, appWidgetId)
            val linkId = Preferences.loadTitlePref(this, appWidgetId).trim()
            val cableUrl = WalltakerSettings.cableUrl(this)
            val existing = subscriptions[appWidgetId]

            if (existing?.linkId == linkId && existing.cableUrl == cableUrl) {
                return@forEach
            }

            closeSubscription(appWidgetId)
            if (currentNetwork != null) {
                fetchCurrentImage(appWidgetId, linkId)
                openSubscription(appWidgetId, linkId, cableUrl)
            }
        }
    }

    private fun openSubscription(appWidgetId: Int, linkId: String, cableUrl: String) {
        if (serviceStopping || currentNetwork == null) return

        Log.d(TAG, "Opening WebSocket for widget $appWidgetId link $linkId at $cableUrl")
        val apiKey = WalltakerSettings.apiKey(this).trim()

        val request = Request.Builder()
            .url(cableUrl)
            .header("User-Agent", CLIENT_NAME)
            .apply {
                if (cableUrl.startsWith("wss://") &&
                    apiKey.isNotEmpty() &&
                    apiKey.all { it.code in 33..126 }
                ) {
                    header("Authorization", "Bearer $apiKey")
                }
            }
            .build()

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                handler.post {
                    if (subscriptions[appWidgetId]?.webSocket !== webSocket || serviceStopping) {
                        webSocket.cancel()
                        return@post
                    }
                    val identifier = JSONObject()
                        .put("channel", "LinkChannel")
                        .put("link_id", linkId)
                        .put("client", CLIENT_NAME)
                        .toString()
                    val message = JSONObject()
                        .put("command", "subscribe")
                        .put("identifier", identifier)
                        .toString()
                    webSocket.send(message)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handler.post {
                    if (subscriptions[appWidgetId]?.webSocket === webSocket && !serviceStopping) {
                        handleMessage(appWidgetId, linkId, text)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                handler.post {
                    if (removeCurrentSubscription(appWidgetId, webSocket)) {
                        Log.d(TAG, "WebSocket failed for widget $appWidgetId: ${t.message}")
                        scheduleReconnect(appWidgetId, linkId, cableUrl)
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handler.post {
                    if (removeCurrentSubscription(appWidgetId, webSocket)) {
                        Log.d(TAG, "WebSocket closed for widget $appWidgetId: $code $reason")
                        scheduleReconnect(appWidgetId, linkId, cableUrl)
                    }
                }
            }
        }

        try {
            val webSocket = client.newWebSocket(request, listener)
            subscriptions[appWidgetId] = LinkSubscription(linkId, cableUrl, webSocket)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Invalid Walltaker WebSocket URL", e)
        }
    }

    private fun fetchCurrentImage(appWidgetId: Int, linkId: String) {
        val baseUrl = WalltakerSettings.baseUrl(this)
        val request = Request.Builder()
            .url(WalltakerSettings.linkApiUrl(this, linkId))
            .header("User-Agent", CLIENT_NAME)
            .build()

        client.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.d(TAG, "Unable to fetch current Walltaker image for widget $appWidgetId: ${e.message}")
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        Log.d(TAG, "Current Walltaker image fetch failed for widget $appWidgetId: ${it.code}")
                        return
                    }
                    val body = it.body?.string().orEmpty()
                    handler.post {
                        // Ignore a response from a deleted widget or an older link/server setting.
                        if (isCurrentLink(appWidgetId, linkId) &&
                            WalltakerSettings.baseUrl(this@WalltakerWebSocketService) == baseUrl
                        ) {
                            updateImageFromLinkJson(appWidgetId, linkId, body)
                        }
                    }
                }
            }
        })
    }

    private fun handleMessage(appWidgetId: Int, linkId: String, text: String) {
        if (!isCurrentLink(appWidgetId, linkId)) return
        try {
            val envelope = JSONObject(text)
            when (envelope.optString("type")) {
                "confirm_subscription" -> {
                    reconnectAttempts.remove(appWidgetId)
            
                    if (rejectedWidgets.remove(appWidgetId)) {
                        updateConnectionNotification()
                    }
            
                    Log.d(TAG, "Subscribed widget $appWidgetId to Walltaker link $linkId")
                    return
                }
            
                "reject_subscription" -> {
                    closeSubscription(appWidgetId)
            
                    if (rejectedWidgets.add(appWidgetId)) {
                        updateConnectionNotification()
                    }
            
                    Log.w(TAG, "Subscription rejected for widget $appWidgetId. Check API key.")
                    return
                }
            }
            val link = envelope.optJSONObject("message") ?: return
            if (!link.optBoolean("success", false)) {
                Log.d(TAG, link.optString("why", "Walltaker link update was not successful."))
                return
            }
            saveImageFromLink(appWidgetId, linkId, link, "Received")
        } catch (e: Exception) {
            Log.d(TAG, "Unable to read Walltaker message for link $linkId: ${e.message}")
        }
    }

    private fun updateImageFromLinkJson(appWidgetId: Int, linkId: String, text: String) {
        try {
            val root = JSONObject(text)
            val link = when {
                root.has("post_url") -> root
                root.optJSONObject("link") != null -> root.optJSONObject("link")
                root.optJSONObject("message") != null -> root.optJSONObject("message")
                else -> null
            } ?: return
            if (link.has("success") && !link.optBoolean("success", false)) return
            saveImageFromLink(appWidgetId, linkId, link, "Fetched current")
        } catch (e: Exception) {
            Log.d(TAG, "Unable to read current Walltaker image for link $linkId: ${e.message}")
        }
    }

    private fun saveImageFromLink(appWidgetId: Int, linkId: String, link: JSONObject, source: String) {
        val postUrl = link.optString("post_url")
        if (postUrl.isEmpty()) return
        Log.d(TAG, "$source Walltaker image for widget $appWidgetId link $linkId")
        Preferences.saveCurrentImgPref(this, appWidgetId, postUrl)
        Preferences.saveCurrentSenderPref(this, appWidgetId, link.optString("set_by"))
        ImageLookup.setImage(this, appWidgetId)
    }

    private fun isCurrentLink(appWidgetId: Int, linkId: String): Boolean {
        return !serviceStopping &&
            Preferences.loadTitlePref(this, appWidgetId).trim() == linkId &&
            appWidgetId in configuredWidgetIds(this)
    }

    private fun removeCurrentSubscription(appWidgetId: Int, webSocket: WebSocket): Boolean {
        if (serviceStopping || subscriptions[appWidgetId]?.webSocket !== webSocket) return false
        subscriptions.remove(appWidgetId)
        return true
    }

    private fun scheduleReconnect(appWidgetId: Int, linkId: String, cableUrl: String) {
        if (serviceStopping || currentNetwork == null || reconnectTasks.containsKey(appWidgetId)) return

        val attempt = reconnectAttempts.getOrDefault(appWidgetId, 0).coerceAtMost(4)
        val delayMs = (RECONNECT_DELAY_MS * (1L shl attempt)).coerceAtMost(MAX_RECONNECT_DELAY_MS)
        reconnectAttempts[appWidgetId] = attempt + 1
        val task = Runnable {
            reconnectTasks.remove(appWidgetId)
            if (isCurrentLink(appWidgetId, linkId) &&
                WalltakerSettings.cableUrl(this) == cableUrl &&
                subscriptions[appWidgetId] == null
            ) {
                fetchCurrentImage(appWidgetId, linkId)
                openSubscription(appWidgetId, linkId, cableUrl)
            }
        }
        reconnectTasks[appWidgetId] = task
        Log.d(TAG, "Reconnecting widget $appWidgetId in ${delayMs}ms")
        handler.postDelayed(task, delayMs)
    }

    private fun closeSubscription(appWidgetId: Int) {
        reconnectTasks.remove(appWidgetId)?.let { handler.removeCallbacks(it) }
        reconnectAttempts.remove(appWidgetId)
        subscriptions.remove(appWidgetId)?.webSocket?.cancel()
    }

    private fun closeAllSubscriptions() {
        (subscriptions.keys + reconnectTasks.keys).toSet().forEach { closeSubscription(it) }
    }

    private fun startForegroundNotification() {
        val manager = notificationManager(this)
    
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.connection_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    
        startForeground(
            NOTIFICATION_ID,
            connectionNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }
    
    private fun updateConnectionNotification() {
        notificationManager(this).notify(
            NOTIFICATION_ID,
            connectionNotification()
        )
    }
    
    private fun connectionNotification(): Notification {
        val openApp = reconnectPendingIntent(this)
    
        val status = if (rejectedWidgets.isEmpty()) {
            R.string.connection_listening
        } else {
            R.string.connection_rejected
        }
    
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(status))
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentIntent(openApp)
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.reconnect),
                    openApp
                ).build()
            )
            .setOngoing(true)
            .build()
    }

    private data class LinkSubscription(
        val linkId: String,
        val cableUrl: String,
        val webSocket: WebSocket
    )

    companion object {
        private const val TAG = "WalltakerWebSocket"
        private const val CHANNEL_ID = "walltaker_websocket_service"
        private const val NOTIFICATION_ID = 2
        private const val RECONNECT_NOTIFICATION_ID = 3
        private const val RECONNECT_DELAY_MS = 10_000L
        private const val MAX_RECONNECT_DELAY_MS = 120_000L
        private const val CLIENT_NAME = "GGWidget/1.0"
        const val ACTION_RECONNECT = "com.example.ggswidget.RECONNECT"

        @Volatile
        private var runningService: WalltakerWebSocketService? = null

        fun configuredWidgetIds(context: Context): IntArray {
            return AppWidgetManager.getInstance(context)
                .getAppWidgetIds(ComponentName(context, ImageWidget::class.java))
                .filter { Preferences.loadTitlePref(context, it).isNotBlank() }
                .toIntArray()
        }

        // Routine widget broadcasts may update a running service, but must not launch one.
        fun refreshIfRunning(): Boolean {
            val service = runningService ?: return false
            service.handler.post { service.syncSubscriptions() }
            return true
        }

        fun startIfConfigured(context: Context, forceReconnect: Boolean = false): Boolean {
            if (configuredWidgetIds(context).isEmpty()) return false
            return start(context, forceReconnect)
        }

        fun start(context: Context, forceReconnect: Boolean = false): Boolean {
            if (!forceReconnect && refreshIfRunning()) return true
            val intent = Intent(context, WalltakerWebSocketService::class.java)
            if (forceReconnect) intent.action = ACTION_RECONNECT
            return try {
                context.startForegroundService(intent)
                true
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Connection start blocked; open the app or tap a widget to reconnect", e)
                showReconnectNotification(context)
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WalltakerWebSocketService::class.java))
            notificationManager(context).cancel(RECONNECT_NOTIFICATION_ID)
        }

        private fun notificationManager(context: Context): NotificationManager {
            return context.getSystemService(NotificationManager::class.java)
        }

        private fun reconnectPendingIntent(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_RECONNECT
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            return PendingIntent.getActivity(
                context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun showReconnectNotification(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return

            val manager = notificationManager(context)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, context.getString(R.string.connection_channel), NotificationManager.IMPORTANCE_LOW)
            )
            manager.notify(
                RECONNECT_NOTIFICATION_ID,
                Notification.Builder(context, CHANNEL_ID)
                    .setContentTitle(context.getString(R.string.connection_paused))
                    .setContentText(context.getString(R.string.connection_reconnect_hint))
                    .setSmallIcon(android.R.drawable.ic_menu_gallery)
                    .setContentIntent(reconnectPendingIntent(context))
                    .setAutoCancel(true)
                    .build()
            )
        }
    }
}
