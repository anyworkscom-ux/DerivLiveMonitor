package com.zichan.derivmonitor

/**
 * Closed-candle EMA(5) pattern detector.
 *
 * SELL (M5): previous/reference candle is fully above EMA and bullish;
 * the newly closed candle is bearish and closes below the reference low.
 *
 * BUY (M15): previous/reference candle is fully below EMA and bearish;
 * the newly closed candle is bullish and closes above the reference high.
 *
 * Only closed candles are passed to this engine. A signal is emitted once
 * per signal-candle epoch.
 */
class StrategySignalEngine(private val emaPeriod: Int = 5) {
    enum class Side { BUY, SELL }

    data class Signal(
        val side: Side,
        val reference: CandleBar,
        val trigger: CandleBar,
        val emaAtReference: Double
    )

    private var lastSellSignalEpoch: Long? = null
    private var lastBuySignalEpoch: Long? = null

    fun reset() {
        lastSellSignalEpoch = null
        lastBuySignalEpoch = null
    }

    fun evaluateClosedCandles(candles: List<CandleBar>, timeframeSeconds: Int): Signal? {
        if (candles.size < emaPeriod + 2) return null
        val referenceIndex = candles.lastIndex - 1
        val triggerIndex = candles.lastIndex
        val reference = candles[referenceIndex]
        val trigger = candles[triggerIndex]
        if (trigger.epoch <= reference.epoch) return null

        val alpha = 2.0 / (emaPeriod + 1.0)
        var ema = candles.first().close
        val emaValues = DoubleArray(candles.size)
        emaValues[0] = ema
        for (i in 1 until candles.size) {
            ema = candles[i].close * alpha + ema * (1.0 - alpha)
            emaValues[i] = ema
        }
        val referenceEma = emaValues[referenceIndex]

        // SELL is evaluated only on the 5-minute candle stream.
        if (timeframeSeconds == 300 &&
            reference.close > reference.open &&
            reference.low > referenceEma &&
            trigger.close < trigger.open &&
            trigger.close < reference.low &&
            lastSellSignalEpoch != trigger.epoch
        ) {
            lastSellSignalEpoch = trigger.epoch
            return Signal(Side.SELL, reference, trigger, referenceEma)
        }

        // BUY is evaluated only on the 15-minute candle stream.
        if (timeframeSeconds == 900 &&
            reference.close < reference.open &&
            reference.high < referenceEma &&
            trigger.close > trigger.open &&
            trigger.close > reference.high &&
            lastBuySignalEpoch != trigger.epoch
        ) {
            lastBuySignalEpoch = trigger.epoch
            return Signal(Side.BUY, reference, trigger, referenceEma)
        }
        return null
    }
}
