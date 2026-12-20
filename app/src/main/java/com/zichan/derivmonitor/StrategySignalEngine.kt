package com.zichan.derivmonitor

/**
 * Exact 5 EMA strategy:
 *
 * SELL on M5:
 * - Signal/reference candle may be bullish or bearish.
 * - Its entire range is above EMA5 (LOW > EMA5), so it does not touch EMA.
 * - It does NOT have to be the candle immediately before the entry candle.
 *   The most recent qualifying non-touch candle is the reference.
 * - A later bearish candle must CLOSE below the reference candle's LOW.
 * - The entry candle must also touch/cross EMA5.
 *
 * BUY on M15 is the exact inverse:
 * - Signal/reference candle may be bullish or bearish.
 * - Its entire range is below EMA5 (HIGH < EMA5).
 * - Use the most recent qualifying non-touch candle as reference.
 * - A later bullish candle must CLOSE above the reference candle's HIGH.
 * - The entry candle must also touch/cross EMA5.
 *
 * evaluateClosedCandles() must only be called when the last item is closed.
 */
class StrategySignalEngine(private val emaPeriod: Int = 5) {
    enum class Side { BUY, SELL }

    data class Signal(
        val side: Side,
        val reference: CandleBar,
        val trigger: CandleBar,
        val emaAtReference: Double,
        val emaAtTrigger: Double
    )

    private var lastSellSignalEpoch: Long? = null
    private var lastBuySignalEpoch: Long? = null

    fun reset() {
        lastSellSignalEpoch = null
        lastBuySignalEpoch = null
    }

    fun evaluateClosedCandles(candles: List<CandleBar>, timeframeSeconds: Int): Signal? {
        if (emaPeriod < 1 || candles.size < emaPeriod + 1) return null
        if (timeframeSeconds != 300 && timeframeSeconds != 900) return null

        val ordered = candles.sortedBy { it.epoch }
        if (ordered.size < emaPeriod + 1) return null
        val triggerIndex = ordered.lastIndex
        val trigger = ordered[triggerIndex]
        if (triggerIndex <= emaPeriod - 1) return null

        val emaValues = calculateEma(ordered)
        val triggerEma = emaValues[triggerIndex] ?: return null

        return if (timeframeSeconds == 300) {
            evaluateSell(ordered, emaValues, trigger, triggerEma, triggerIndex)
        } else {
            evaluateBuy(ordered, emaValues, trigger, triggerEma, triggerIndex)
        }
    }

    private fun evaluateSell(
        candles: List<CandleBar>,
        emaValues: List<Double?>,
        trigger: CandleBar,
        triggerEma: Double,
        triggerIndex: Int
    ): Signal? {
        if (lastSellSignalEpoch == trigger.epoch) return null

        // Scan backwards: the reference may be several candles before the trigger.
        // The latest candle whose complete range stayed above EMA5 is the reference.
        var reference: CandleBar? = null
        var referenceEma = 0.0
        for (i in triggerIndex - 1 downTo emaPeriod - 1) {
            val ema = emaValues[i] ?: continue
            val candidate = candles[i]
            if (candidate.low > ema) {
                reference = candidate
                referenceEma = ema
                break
            }
        }
        val ref = reference ?: return null

        val bearishEntry = trigger.close < trigger.open
        val closesBelowReferenceLow = trigger.close < ref.low
        val entryTouchesEma = trigger.low <= triggerEma && trigger.high >= triggerEma

        if (bearishEntry && closesBelowReferenceLow && entryTouchesEma) {
            lastSellSignalEpoch = trigger.epoch
            return Signal(Side.SELL, ref, trigger, referenceEma, triggerEma)
        }
        return null
    }

    private fun evaluateBuy(
        candles: List<CandleBar>,
        emaValues: List<Double?>,
        trigger: CandleBar,
        triggerEma: Double,
        triggerIndex: Int
    ): Signal? {
        if (lastBuySignalEpoch == trigger.epoch) return null

        // Exact inverse of SELL: latest candle whose complete range stayed below EMA5.
        var reference: CandleBar? = null
        var referenceEma = 0.0
        for (i in triggerIndex - 1 downTo emaPeriod - 1) {
            val ema = emaValues[i] ?: continue
            val candidate = candles[i]
            if (candidate.high < ema) {
                reference = candidate
                referenceEma = ema
                break
            }
        }
        val ref = reference ?: return null

        val bullishEntry = trigger.close > trigger.open
        val closesAboveReferenceHigh = trigger.close > ref.high
        val entryTouchesEma = trigger.low <= triggerEma && trigger.high >= triggerEma

        if (bullishEntry && closesAboveReferenceHigh && entryTouchesEma) {
            lastBuySignalEpoch = trigger.epoch
            return Signal(Side.BUY, ref, trigger, referenceEma, triggerEma)
        }
        return null
    }

    /**
     * EMA is seeded with the first SMA(period), then uses the standard
     * 2/(period+1) smoothing factor, matching the conventional EMA calculation.
     */
    private fun calculateEma(candles: List<CandleBar>): List<Double?> {
        val result = MutableList<Double?>(candles.size) { null }
        if (candles.size < emaPeriod) return result

        var ema = candles.take(emaPeriod).map { it.close }.average()
        result[emaPeriod - 1] = ema
        val alpha = 2.0 / (emaPeriod + 1.0)

        for (i in emaPeriod until candles.size) {
            ema = candles[i].close * alpha + ema * (1.0 - alpha)
            result[i] = ema
        }
        return result
    }
}
