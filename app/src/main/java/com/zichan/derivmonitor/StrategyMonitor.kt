package com.zichan.derivmonitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Independent M5 and M15 closed-candle monitor for one selected watchlist symbol.
 * Reconnects after socket failures and reports API errors instead of silently
 * abandoning the strategy stream.
 */
class StrategyMonitor(
    context: Context,
    private val symbol: String,
    private val displayName: String,
    private val onSignal: ((StrategySignalEngine.Signal, Int) -> Unit)? = null
) {
    private val appContext = context.applicationContext
    private val endpoint = "wss://api.derivws.com/trading/v1/options/ws/public"
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()
    private val handler = Handler(Looper.getMainLooper())

    private data class StreamState(
        val seconds: Int,
        val engine: StrategySignalEngine = StrategySignalEngine(5),
        val bars: MutableList<CandleBar> = mutableListOf(),
        var socket: WebSocket? = null,
        var currentEpoch: Long? = null,
        var retryAttempt: Int = 0,
        var reconnectTask: Runnable? = null,
        var lastMessageAt: Long = 0L
    )

    private val streams = listOf(StreamState(300), StreamState(900))
    @Volatile private var stopped = false

    fun start() {
        stopped = false
        createChannel()
        streams.forEach { connect(it) }
    }

    @Synchronized
    private fun connect(state: StreamState) {
        if (stopped || state.socket != null) return
        state.reconnectTask?.let { handler.removeCallbacks(it) }
        state.reconnectTask = null

        state.socket = client.newWebSocket(
            Request.Builder().url(endpoint).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (stopped || webSocket !== state.socket) {
                        webSocket.cancel()
                        return
                    }
                    state.retryAttempt = 0
                    state.lastMessageAt = System.currentTimeMillis()
                    val request = JSONObject()
                        .put("ticks_history", symbol)
                        .put("adjust_start_time", 1)
                        .put("count", 200)
                        .put("end", "latest")
                        .put("style", "candles")
                        .put("granularity", state.seconds)
                        .put("subscribe", 1)
                    if (!webSocket.send(request.toString())) {
                        Log.w(TAG, "History subscription send failed: $symbol M${state.seconds / 60}")
                        disconnectAndRetry(state, webSocket)
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (stopped || webSocket !== state.socket) return
                    state.lastMessageAt = System.currentTimeMillis()
                    try {
                        val json = JSONObject(text)
                        if (json.has("error")) {
                            val message = json.optJSONObject("error")?.optString("message") ?: "Unknown Deriv API error"
                            Log.e(TAG, "Deriv API error for $symbol M${state.seconds / 60}: $message")
                            disconnectAndRetry(state, webSocket)
                            return
                        }

                        val array = json.optJSONArray("candles")
                        if (array != null) {
                            synchronized(state) {
                                state.bars.clear()
                                for (i in 0 until array.length()) {
                                    val c = array.optJSONObject(i) ?: continue
                                    state.bars.add(CandleBar(
                                        c.optLong("epoch"), c.optDouble("open"),
                                        c.optDouble("high"), c.optDouble("low"), c.optDouble("close")
                                    ))
                                }
                                state.bars.sortBy { it.epoch }
                                state.currentEpoch = state.bars.lastOrNull()?.epoch
                            }
                            Log.i(TAG, "Loaded ${state.bars.size} candles: $symbol M${state.seconds / 60}")
                            return
                        }

                        val ohlc = json.optJSONObject("ohlc") ?: return
                        val incoming = CandleBar(
                            ohlc.optLong("open_time", ohlc.optLong("epoch")),
                            ohlc.optDouble("open"), ohlc.optDouble("high"),
                            ohlc.optDouble("low"), ohlc.optDouble("close")
                        )
                        var signal: StrategySignalEngine.Signal? = null
                        synchronized(state) {
                            val currentEpoch = state.currentEpoch
                            if (currentEpoch == null) {
                                state.bars.add(incoming)
                                state.currentEpoch = incoming.epoch
                            } else if (incoming.epoch == currentEpoch) {
                                if (state.bars.isNotEmpty()) state.bars[state.bars.lastIndex] = incoming
                            } else if (incoming.epoch > currentEpoch) {
                                // The old last candle is now closed. Evaluate it once before appending new live candle.
                                signal = state.engine.evaluateClosedCandles(state.bars, state.seconds)
                                state.bars.add(incoming)
                                if (state.bars.size > 220) state.bars.removeAt(0)
                                state.currentEpoch = incoming.epoch
                            }
                        }
                        signal?.let { deliver(it, state.seconds) }
                    } catch (e: Exception) {
                        Log.e(TAG, "Failed to parse strategy stream: $symbol M${state.seconds / 60}", e)
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.e(TAG, "Strategy socket failure: $symbol M${state.seconds / 60}; HTTP=${response?.code}", t)
                    if (webSocket === state.socket) state.socket = null
                    scheduleReconnect(state)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    Log.w(TAG, "Strategy socket closed: $symbol M${state.seconds / 60}; $code $reason")
                    if (webSocket === state.socket) state.socket = null
                    scheduleReconnect(state)
                }
            }
        )
    }

    private fun disconnectAndRetry(state: StreamState, webSocket: WebSocket) {
        if (webSocket === state.socket) {
            state.socket = null
            webSocket.cancel()
            scheduleReconnect(state)
        }
    }

    @Synchronized
    private fun scheduleReconnect(state: StreamState) {
        if (stopped || state.reconnectTask != null) return
        val delaySeconds = min(60L, 2L shl state.retryAttempt.coerceAtMost(5))
        state.retryAttempt = (state.retryAttempt + 1).coerceAtMost(6)
        val task = Runnable {
            state.reconnectTask = null
            if (!stopped && state.socket == null) connect(state)
        }
        state.reconnectTask = task
        handler.postDelayed(task, delaySeconds * 1000L)
        Log.w(TAG, "Retrying $symbol M${state.seconds / 60} in $delaySeconds seconds")
    }

    private fun deliver(signal: StrategySignalEngine.Signal, timeframeSeconds: Int) {
        onSignal?.invoke(signal, timeframeSeconds)
        val side = if (signal.side == StrategySignalEngine.Side.SELL) "Bearish" else "Bullish"
        val message = if (signal.side == StrategySignalEngine.Side.SELL) {
            "Sir, Bearish Setup Ready"
        } else {
            "Sir, Bullish Setup Ready"
        }
        val intent = Intent(appContext, ChartActivity::class.java).apply {
            putExtra(ChartActivity.EXTRA_SYMBOL, symbol)
            putExtra(ChartActivity.EXTRA_NAME, displayName)
            putExtra(ChartActivity.EXTRA_CATEGORY, "Market")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val pending = PendingIntent.getActivity(
            appContext, (symbol + timeframeSeconds + side).hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(appContext, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Zichan Market Monitor")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(
                "$message\n$displayName · M${if (timeframeSeconds == 300) "5" else "15"} · EMA 5"
            ))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setAutoCancel(true)
            .setContentIntent(pending)
            .setVibrate(longArrayOf(0, 250, 120, 250))
            .build()
        val manager = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify((symbol + timeframeSeconds + side).hashCode(), notification)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = appContext.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "EMA Strategy Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Closed-candle EMA 5 bullish and bearish setup notifications"
                    enableVibration(true)
                }
            )
        }
    }

    @Synchronized
    fun stop() {
        stopped = true
        streams.forEach {
            it.reconnectTask?.let(handler::removeCallbacks)
            it.reconnectTask = null
            it.socket?.cancel()
            it.socket = null
        }
        client.dispatcher.executorService.shutdown()
    }

    companion object {
        private const val TAG = "ZichanStrategyMonitor"
        private const val CHANNEL = "zichan_ema_strategy_alerts"
    }
}
