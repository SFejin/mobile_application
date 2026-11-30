package com.example.safetymonitor.detection.events

import com.example.safetymonitor.network.HeartAssessment
import com.example.safetymonitor.watch.WatchSummary

internal data class VitalTestResult(val event: DetectedEvent, val heart: HeartAssessment?)

/** Isolated synthetic windows; never overwrites watch data or production detector state. */
internal fun runVitalTest(skin: Boolean, now: Long): VitalTestResult {
    val rule = VitalRule(EventSettings.fixedConfig)
    var result = emptyList<DetectedEvent>()
    for (i in 0..7) {
        val end = now - (7 - i) * 300_000L
        val sample = WatchSummary(end - 300_000L, end, 5,
            if (!skin && i >= 6) 130.0 else 80.0,
            if (skin && i >= 6) 35.0 else 33.0, 25.0, 10, 10)
        result = rule.evaluate(sample, end)
    }
    val event = result.single()
    return VitalTestResult(
        event.copy(sender = event.sender + " · 테스트", description = "[테스트] " + event.description),
        if (skin) null else checkNotNull(rule.heartAssessment)
    )
}
