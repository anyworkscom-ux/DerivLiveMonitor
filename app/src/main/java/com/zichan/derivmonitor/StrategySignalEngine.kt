package com.zichan.derivmonitor

/**
 * Strict EMA-5 candle-break strategy.
 *
 * SELL: M5 only. The immediately preceding CLOSED reference candle must CLOSE
 * above EMA5. The next CLOSED candle must break its LOW and CLOSE below that
 * LOW. Only then return SELL.
 *
 * BUY: M15 only. Exact inverse: reference candle CLOSES below EMA5, and the
 * next CLOSED candle breaks its HIGH and CLOSES above that HIGH.
 *
 * Input candles must be chronological and the final item must be closed.
 */
class StrategySignalEngine(
    private val emaPeriod: Int = 5
) {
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
        if (emaPeriod < 1 || candles.size < emaPeriod + 2) return null
        if (timeframeSeconds != 300 && timeframeSeconds != 900) return null

        val triggerIndex = candles.lastIndex
        val referenceIndex = triggerIndex - 1
        if (referenceIndex < emaPeriod) return null

        val trigger = candles[triggerIndex]
        val reference = candles[referenceIndex]
        if (trigger.epoch <= reference.epoch) return null

        // Calculate EMA5 chronologically through the reference candle.
        val alpha = 2.0 / (emaPeriod + 1.0)
        var ema = candles.first().close
        for (i in 1..referenceIndex) {
            ema = candles[i].close * alpha + ema * (1.0 - alpha)
        }

        if (timeframeSeconds == 300) {
            if (lastSellSignalEpoch == trigger.epoch) return null

            // SELL reference candle closes above EMA5.
            val referenceAboveEma = reference.close > ema
            // Following candle must break AND close below reference low.
            val bearishBreakAndClose =
                trigger.low < reference.low && trigger.close < reference.low

            if (referenceAboveEma && bearishBreakAndClose) {
                lastSellSignalEpoch = trigger.epoch
                return Signal(Side.SELL, reference, trigger, ema)
            }
        } else {
            if (lastBuySignalEpoch == trigger.epoch) return null

            // BUY reference candle closes below EMA5.
            val referenceBelowEma = reference.close < ema
            // Following candle must break AND close above reference high.
            val bullishBreakAndClose =
                trigger.high > reference.high && trigger.close > reference.high

            if (referenceBelowEma && bullishBreakAndClose) {
                lastBuySignalEpoch = trigger.epoch
                return Signal(Side.BUY, reference, trigger, ema)
            }
        }
        return null
    }
}
