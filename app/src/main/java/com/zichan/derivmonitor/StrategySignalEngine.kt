package com.zichan.derivmonitor

import kotlin.math.abs

/**
 * Closed-candle 5 EMA strategy.
 *
 * SELL M5: find the most recent candle wholly above EMA (its low is above EMA).
 * The later trigger candle must touch EMA and break the signal candle low.
 * Confirmation is a close below the signal low, bearish body engulfing the
 * signal body, or a bearish dominance candle (body >= 70% of its range).
 *
 * BUY M15 is the exact inverse.
 *
 * The caller must pass candles in chronological order and must only evaluate
 * after a new candle opens, so the final candle in the list is fully closed.
 */
class StrategySignalEngine(
    private val emaPeriod: Int = 5,
    private val maxSignalLookback: Int = 30,
    private val dominanceBodyRatio: Double = 0.70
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

        val ordered = candles
        val triggerIndex = ordered.lastIndex
        val trigger = ordered[triggerIndex]
        val alpha = 2.0 / (emaPeriod + 1.0)
        val emaValues = DoubleArray(ordered.size)
        var ema = ordered.first().close
        emaValues[0] = ema
        for (i in 1 until ordered.size) {
            ema = ordered[i].close * alpha + ema * (1.0 - alpha)
            emaValues[i] = ema
        }

        val isSellStream = timeframeSeconds == 300
        val alreadySignalled = if (isSellStream) lastSellSignalEpoch == trigger.epoch
                               else lastBuySignalEpoch == trigger.epoch
        if (alreadySignalled) return null

        // The most recent candle that did not touch EMA is the signal candle.
        val firstCandidate = (triggerIndex - 1).coerceAtLeast(0)
        val lastCandidate = (triggerIndex - maxSignalLookback).coerceAtLeast(0)
        for (referenceIndex in firstCandidate downTo lastCandidate) {
            val reference = ordered[referenceIndex]
            if (trigger.epoch <= reference.epoch) continue
            val referenceEma = emaValues[referenceIndex]
            val signalAbove = reference.low > referenceEma
            val signalBelow = reference.high < referenceEma

            if (isSellStream && !signalAbove) continue
            if (!isSellStream && !signalBelow) continue

            // The trigger must return to/touch EMA and pierce the signal extreme.
            val touchesEma = trigger.low <= emaValues[triggerIndex] &&
                trigger.high >= emaValues[triggerIndex]
            if (!touchesEma) return null

            val range = trigger.high - trigger.low
            if (range <= 0.0) return null
            val body = abs(trigger.close - trigger.open)
            val bodyRatio = body / range

            if (isSellStream) {
                val breaksSignalLow = trigger.low < reference.low
                if (!breaksSignalLow) return null
                val fullClose = trigger.close < reference.low
                val bearishEngulfing = trigger.close < trigger.open &&
                    reference.close > reference.open &&
                    trigger.open >= reference.close &&
                    trigger.close <= reference.open
                val bearishDominance = trigger.close < trigger.open &&
                    bodyRatio >= dominanceBodyRatio &&
                    trigger.close <= reference.close
                if (fullClose || bearishEngulfing || bearishDominance) {
                    lastSellSignalEpoch = trigger.epoch
                    return Signal(Side.SELL, reference, trigger, referenceEma)
                }
                return null
            } else {
                val breaksSignalHigh = trigger.high > reference.high
                if (!breaksSignalHigh) return null
                val fullClose = trigger.close > reference.high
                val bullishEngulfing = trigger.close > trigger.open &&
                    reference.close < reference.open &&
                    trigger.open <= reference.close &&
                    trigger.close >= reference.open
                val bullishDominance = trigger.close > trigger.open &&
                    bodyRatio >= dominanceBodyRatio &&
                    trigger.close >= reference.close
                if (fullClose || bullishEngulfing || bullishDominance) {
                    lastBuySignalEpoch = trigger.epoch
                    return Signal(Side.BUY, reference, trigger, referenceEma)
                }
                return null
            }
        }
        return null
    }
}
