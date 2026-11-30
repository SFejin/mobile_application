package com.example.safetymonitor.network

import com.example.safetymonitor.sos.SosSession
import com.example.safetymonitor.sos.SosStore
import com.example.safetymonitor.watch.WatchSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.time.Instant

/** Main-thread entry points; one process-owned sender preserves start/sample/stop order. */
object WorkerStatusReporter : WorkerStatusSender(
    CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    currentSession = { SosStore.session.value }
)

open class WorkerStatusSender(
    scope: CoroutineScope,
    private val currentSession: () -> SosSession?,
    private val now: () -> Long = System::currentTimeMillis,
    private val send: suspend (SosSession, WorkerStatusRequest) -> WorkerStatusResult = { session, request ->
        WorkerApiClient(session.server, session.server.startsWith("http://")).reportStatus(session.token, request)
    }
) {
    private data class Pending(
        val session: SosSession,
        val request: WorkerStatusRequest,
        val done: CompletableDeferred<Unit>,
        val resetOf: HeartAssessment?
    )
    private val queue = Channel<Pending>(Channel.UNLIMITED)
    private var running: SosSession? = null
    private var unsupported: SosSession? = null
    private var lastReported = 0L
    private var confirmedHeart: Pair<SosSession, HeartAssessment>? = null
    private var stopping: Pair<SosSession, Deferred<Unit>>? = null
    private val mutable = MutableStateFlow("상태 보고 대기")
    val state = mutable.asStateFlow()

    init {
        scope.launch {
            for (item in queue) {
                try {
                    val session = item.session
                    if (currentSession() !== session || !session.valid() || session.isDevelopment || unsupported === session) continue
                    if (item.resetOf != null && confirmedHeart != (session to item.resetOf)) continue
                    val result = send(session, item.request)
                    if (currentSession() === session) {
                        val request = item.request
                        val heart = request.heart
                        if (heart != null && result.heart == heart && result.heartRateDataStatus != HeartRateDataStatus.NOT_RECEIVED &&
                            result.monitoringStatus == request.monitoringStatus && result.reportedAt == request.reportedAt) {
                            confirmedHeart = session to heart
                        }
                        mutable.value = when {
                            result.monitoringStatus != request.monitoringStatus || result.reportedAt != request.reportedAt ->
                                "상태 응답 불일치 · 서버 확인 필요"
                            // When the request has no new assessment, the server can return an older one.
                            heart == null -> "상태 보고 완료"
                            result.heart != heart || result.heartRateDataStatus == HeartRateDataStatus.NOT_RECEIVED ->
                                "심박 상태 응답 불일치 · 서버 확인 필요"
                            result.heartRateDataStatus == HeartRateDataStatus.STALE ->
                                "심박 상태 보고 완료 · 서버에서 측정값 만료 처리"
                            heart.status == HeartRateStatus.DANGER -> "심박 위험 상태 보고 완료"
                            else -> "심박 정상 상태 보고 완료"
                        }
                    }
                } catch (e: CancellationException) { throw e
                } catch (e: WorkerApiException) {
                    if (e.httpStatus == 401) item.session.invalidate()
                    if (e.httpStatus == 404 || e.httpStatus == 405) unsupported = item.session
                    if (currentSession() === item.session) mutable.value =
                        if (unsupported === item.session) "서버 상태 보고 API 미지원 · SOS 이벤트 전송은 유지"
                        else "상태 보고 거절 · HTTP ${e.httpStatus}"
                } catch (_: IOException) {
                    if (currentSession() === item.session) mutable.value = "상태 보고 통신 오류 · 다음 새 상태에서 다시 전송"
                } finally { item.done.complete(Unit) }
            }
        }
    }

    private fun enqueue(session: SosSession, status: MonitoringStatus, watch: WatchSnapshot? = null,
        heart: HeartAssessment? = null, resetOf: HeartAssessment? = null): Deferred<Unit> {
        val done = CompletableDeferred<Unit>()
        if (!session.valid() || session.isDevelopment || currentSession() !== session || unsupported === session) {
            done.complete(Unit)
            return done
        }
        // Millisecond server precision: even rapid start/stop must have distinct timestamps.
        lastReported = maxOf(now(), lastReported + 1)
        val request = WorkerStatusRequest(status, Instant.ofEpochMilli(lastReported),
            watch?.receivedAt?.let(Instant::ofEpochMilli), heart)
        queue.trySend(Pending(session, request, done, resetOf))
        return done
    }

    fun start(session: SosSession) {
        if (running === session) return
        running = session
        stopping = null
        confirmedHeart = null
        mutable.value = if (session.isDevelopment) "개발 모드 · 서버 전송 없음"
            else if (unsupported === session) "서버 상태 보고 API 미지원 · SOS 이벤트 전송은 유지" else "상태 보고 중"
        enqueue(session, MonitoringStatus.RUNNING)
    }

    fun sample(session: SosSession, watch: WatchSnapshot, heart: HeartAssessment?) {
        if (running === session) enqueue(session, MonitoringStatus.RUNNING, watch, heart)
    }

    fun reportHeartTest(session: SosSession, heart: HeartAssessment) {
        if (running === session) enqueue(session, MonitoringStatus.RUNNING, heart = heart)
    }

    fun finishHeartTest(session: SosSession, test: HeartAssessment) {
        if (running !== session || test.status != HeartRateStatus.DANGER) return
        // The server rejects older observations. Advance by one millisecond so this
        // clears the test without overriding a newer measurement from another client.
        val reset = HeartAssessment(HeartRateStatus.NORMAL, test.measuredAt.plusMillis(1))
        enqueue(session, MonitoringStatus.RUNNING, heart = reset, resetOf = test)
    }

    fun stop(session: SosSession): Deferred<Unit> {
        stopping?.takeIf { it.first === session }?.let { return it.second }
        if (running === session) running = null
        return enqueue(session, MonitoringStatus.STOPPED).also { stopping = session to it }
    }
}
