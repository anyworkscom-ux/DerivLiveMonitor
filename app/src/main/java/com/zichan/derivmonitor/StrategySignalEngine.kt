package com.zichan.derivmonitor

/**
 * Implements the supplied "5 EMA Strategy" rules exactly.
 *
 * SELL (M5):
 * 1) Signal candle must be completely above EMA5 (LOW > EMA5), so it does
 *    not touch the EMA. Candle colour is irrelevant.
 * 2) The immediately following, fully CLOSED entry candle must break the
 *    signal candle LOW and also touch/cross EMA5.
 *
 * BUY (M15): exact inverse:
 * 1) Signal candle completely below EMA5 (HIGH < EMA5), colour irrelevant.
 * 2) The immediately following, fully CLOSED entry candle breaks the
 *    signal candle HIGH and also touches/crosses EMA5.
 *
 * Caller must supply candles in chronological order and evaluate only once
 * the next candle has opened, making the last candle in the list closed.
 */
class StrategySignalEngine(
    private val emaPeriod: Int = 5
) {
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
        if (emaPeriod < 1 || candles.size < emaPeriod + 2) return null
        if (timeframeSeconds != 300 && timeframeSeconds != 900) return null

        val triggerIndex = candles.lastIndex
        val referenceIndex = triggerIndex - 1
        if (referenceIndex < 1) return null

        val reference = candles[referenceIndex]
        val trigger = candles[triggerIndex]
        if (trigger.epoch <= reference.epoch) return null

        // EMA values are calculated from candle CLOSE prices in chronological order.
        val alpha = 2.0 / (emaPeriod + 1.0)
        var ema = candles.first().close
        var emaAtReference = ema
        var emaAtTrigger = ema
        for (i in 1..triggerIndex) {
            ema = candles[i].close * alpha + ema * (1.0 - alpha)
            if (i == referenceIndex) emaAtReference = ema
            if (i == triggerIndex) emaAtTrigger = ema
        }

        if (timeframeSeconds == 300) {
            // SELL: signal candle fully above EMA5, irrespective of candle colour.
            if (lastSellSignalEpoch == trigger.epoch) return null
            val signalDoesNotTouchEma = reference.low > emaAtReference
            // Entry candle must break the signal LOW and touch/cross EMA5.
            val breaksSignalLow = trigger.low < reference.low
            val touchesEma = trigger.low <= emaAtTrigger && trigger.high >= emaAtTrigger

            if (signalDoesNotTouchEma && breaksSignalLow && touchesEma) {
                lastSellSignalEpoch = trigger.epoch
                return Signal(Side.SELL, reference, trigger, emaAtReference, emaAtTrigger)
            }
        } else {
            // BUY: exact inverse; signal candle fully below EMA5.
            if (lastBuySignalEpoch == trigger.epoch) return null
            val signalDoesNotTouchEma = reference.high < emaAtReference
            // Entry candle must break the signal HIGH and touch/cross EMA5.
            val breaksSignalHigh = trigger.high > reference.high
            val touchesEma = trigger.low <= emaAtTrigger && trigger.high >= emaAtTrigger

            if (signalDoesNotTouchEma && breaksSignalHigh && touchesEma) {
                lastBuySignalEpoch = trigger.epoch
                return Signal(Side.BUY, reference, trigger, emaAtReference, emaAtTrigger)
            }
        }
        return null
    }
}
