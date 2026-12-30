package com.example.telegramalramrelay.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.telegramalramrelay.data.SettingsRepository
import com.example.telegramalramrelay.domain.NotificationReplyExtractor
import com.example.telegramalramrelay.domain.ReplyActionStore
import com.example.telegramalramrelay.domain.ReplyEchoSuppressor
import com.example.telegramalramrelay.domain.ReplyRouteAction
import com.example.telegramalramrelay.domain.TelegramReplyRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class ReplyPollPlan(
    val shouldPoll: Boolean,
    val timeoutSeconds: Int = 50,
    val postPollDelayMs: Long = 0L
)

class ReplyPollingPolicy(
    private val activeWindowMs: Long = 20 * 60_000L,
    private val idleSleepWindowMs: Long = 2 * 60 * 60_000L,
    private val activeTimeoutSeconds: Int = 50,
    private val warmTimeoutSeconds: Int = 50,
    private val warmPostPollDelayMs: Long = 20_000L
) {
    private val conflictBackoffMs = longArrayOf(60_000L, 120_000L, 300_000L)
    private val generalErrorBackoffMs = longArrayOf(10_000L, 30_000L, 60_000L, 180_000L, 300_000L)

    fun plan(
        hasTargets: Boolean,
        lastActivityMillis: Long,
        nowMillis: Long
    ): ReplyPollPlan {
        if (!hasTargets || lastActivityMillis <= 0L) {
            return ReplyPollPlan(shouldPoll = false)
        }
        val idleMs = (nowMillis - lastActivityMillis).coerceAtLeast(0L)
        return when {
            idleMs < activeWindowMs -> ReplyPollPlan(
                shouldPoll = true,
                timeoutSeconds = activeTimeoutSeconds,
                postPollDelayMs = 0L
            )
            idleMs < idleSleepWindowMs -> ReplyPollPlan(
                shouldPoll = true,
                timeoutSeconds = warmTimeoutSeconds,
                postPollDelayMs = warmPostPollDelayMs
            )
            else -> ReplyPollPlan(shouldPoll = false)
        }
    }

    fun errorBackoffMs(httpCode: Int, errorStreak: Int): Long {
        return when (httpCode) {
            401, 404 -> 300_000L
            409 -> conflictBackoffMs[errorStreak.coerceIn(0, conflictBackoffMs.lastIndex)]
            else -> generalErrorBackoffMs[errorStreak.coerceIn(0, generalErrorBackoffMs.lastIndex)]
        }
    }
}

object TelegramReplyPoller {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val policy = ReplyPollingPolicy()

    @Volatile
    private var lastActivityMillis: Long = 0L

    private var pollingJob: Job? = null
    private var activeBotToken: String? = null

    private val _isPolling = MutableStateFlow(false)
    val isPolling: StateFlow<Boolean> = _isPolling.asStateFlow()

    fun notifyReplyActivity(context: Context) {
        lastActivityMillis = System.currentTimeMillis()
        syncState(context)
    }

    fun syncState(context: Context) {
        val appCtx = context.applicationContext
        scope.launch {
            syncStateInternal(appCtx)
        }
    }

    fun stop() {
        scope.launch {
            mutex.withLock {
                pollingJob?.cancelAndJoin()
                pollingJob = null
                activeBotToken = null
                _isPolling.value = false
            }
        }
    }

    suspend fun <T> withPausedPolling(context: Context, block: suspend () -> T): T {
        val appCtx = context.applicationContext
        mutex.withLock {
            pollingJob?.cancelAndJoin()
            pollingJob = null
            activeBotToken = null
            _isPolling.value = false
        }
        return try {
            block()
        } finally {
            syncStateInternal(appCtx)
        }
    }

    private suspend fun syncStateInternal(appCtx: Context) {
        mutex.withLock {
            val repo = SettingsRepository.getInstance(appCtx)
            val settings = repo.currentSettings()
            val cleanToken = settings.botToken.trim()
            val pollPlan = policy.plan(
                hasTargets = ReplyActionStore.hasAnyTargets(),
                lastActivityMillis = lastActivityMillis,
                nowMillis = System.currentTimeMillis()
            )
            val shouldRun = settings.telegramReplyEnabled &&
                TelegramApi.isValidBotToken(cleanToken) &&
                repo.getAuthorizedChatIds().isNotEmpty() &&
                pollPlan.shouldPoll

            if (!shouldRun) {
                pollingJob?.cancelAndJoin()
                pollingJob = null
                activeBotToken = null
                _isPolling.value = false
                return
            }

            if (pollingJob?.isActive == true && activeBotToken == cleanToken) {
                _isPolling.value = true
                return
            }

            pollingJob?.cancelAndJoin()
            activeBotToken = cleanToken
            _isPolling.value = true
            pollingJob = scope.launch {
                runPollingLoop(appCtx)
            }
        }
    }

    private suspend fun runPollingLoop(appCtx: Context) {
        val repo = SettingsRepository.getInstance(appCtx)
        var errorStreak = 0

        try {
            while (scope.isActive) {
                val settings = repo.currentSettings()
                val authorizedChatIds = repo.getAuthorizedChatIds()
                if (!settings.telegramReplyEnabled ||
                    !TelegramApi.isValidBotToken(settings.botToken) ||
                    authorizedChatIds.isEmpty()
                ) {
                    break
                }

                val pollPlan = policy.plan(
                    hasTargets = ReplyActionStore.hasAnyTargets(),
                    lastActivityMillis = lastActivityMillis,
                    nowMillis = System.currentTimeMillis()
                )
                if (!pollPlan.shouldPoll) {
                    break
                }

                if (!isNetworkAvailable(appCtx)) {
                    delay(60_000L)
                    continue
                }

                val cleanToken = settings.botToken.trim()
                var lastUpdateId = repo.getLastTelegramUpdateId()

                // On first launch, skip historical updates so old Telegram messages never trigger replies
                if (lastUpdateId == 0L) {
                    val (latestId, initResult) = TelegramApi.fetchLatestUpdateId(cleanToken)
                    if (!initResult.success) {
                        val waitMs = policy.errorBackoffMs(initResult.httpCode, errorStreak)
                        errorStreak++
                        delay(waitMs)
                        continue
                    }
                    lastUpdateId = latestId ?: 1L
                    repo.setLastTelegramUpdateId(lastUpdateId)
                    errorStreak = 0
                }

                val (updates, pollResult) = TelegramApi.pollUpdates(
                    botToken = cleanToken,
                    offset = lastUpdateId + 1L,
                    timeoutSeconds = pollPlan.timeoutSeconds
                )

                if (!pollResult.success) {
                    val waitMs = policy.errorBackoffMs(pollResult.httpCode, errorStreak)
                    errorStreak++
                    delay(waitMs)
                    continue
                }

                errorStreak = 0
                if (updates.isNotEmpty()) {
                    lastActivityMillis = System.currentTimeMillis()
                }
                for (incoming in updates) {
                    if (incoming.updateId > lastUpdateId) {
                        lastUpdateId = incoming.updateId
                        repo.setLastTelegramUpdateId(lastUpdateId)
                    }

                    when (
                        val action = TelegramReplyRouter.route(
                            incoming = incoming,
                            authorizedChatIds = repo.getAuthorizedChatIds(),
                            registry = ReplyActionStore.registry()
                        )
                    ) {
                        ReplyRouteAction.Ignore -> Unit
                        is ReplyRouteAction.ExecuteReply -> {
                            val echoRecordId = ReplyEchoSuppressor.recordReplySent(
                                notificationKey = action.target.notificationKey,
                                packageName = action.target.packageName,
                                senderTitle = action.target.senderTitle,
                                originalText = action.target.originalText,
                                rawNotificationText = action.target.rawNotificationText,
                                replyText = action.replyText
                            )
                            val replyRes = NotificationReplyExtractor.sendInlineReply(
                                context = appCtx,
                                target = action.target,
                                replyText = action.replyText
                            )
                            if (replyRes.isFailure) {
                                ReplyEchoSuppressor.cancelRecord(echoRecordId)
                            }
                            val feedback = if (replyRes.isSuccess) {
                                "✅ [${action.target.appName}] ${action.target.senderTitle}에게 답장 전송 완료"
                            } else {
                                val reason = replyRes.exceptionOrNull()?.message ?: "알 수 없는 오류"
                                "❌ [${action.target.appName}] 답장 전송 실패: $reason"
                            }
                            TelegramApi.sendMessage(
                                botToken = cleanToken,
                                chatId = incoming.chatId,
                                text = feedback,
                                replyToMessageId = incoming.messageId
                            )
                        }
                        is ReplyRouteAction.SendFeedback -> {
                            TelegramApi.sendMessage(
                                botToken = cleanToken,
                                chatId = action.chatId,
                                text = action.message,
                                replyToMessageId = action.replyToMessageId
                            )
                        }
                    }
                }

                if (updates.isEmpty() && pollPlan.postPollDelayMs > 0L) {
                    delay(pollPlan.postPollDelayMs)
                }
            }
        } finally {
            _isPolling.value = false
        }
    }

    private fun isNetworkAvailable(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return true
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (_: Exception) {
            true
        }
    }
}
