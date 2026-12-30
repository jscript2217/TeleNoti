package com.example.telegramalramrelay

import com.example.telegramalramrelay.data.DeliveryStatus
import com.example.telegramalramrelay.data.NotificationLogItem
import com.example.telegramalramrelay.domain.ReplyActionRegistry
import com.example.telegramalramrelay.domain.ReplyEchoSuppressorTracker
import com.example.telegramalramrelay.domain.ReplyRouteAction
import com.example.telegramalramrelay.domain.ReplyTarget
import com.example.telegramalramrelay.domain.TelegramReplyRouter
import com.example.telegramalramrelay.network.IncomingTelegramReply
import com.example.telegramalramrelay.network.ReplyPollingPolicy
import com.example.telegramalramrelay.network.TelegramApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramReplyTest {

    @Test
    fun parseIncomingUpdates_extractsRepliesIgnoresNonTextAndMalformedJson() {
        val json = """
            {
              "ok": true,
              "result": [
                {
                  "update_id": 1001,
                  "message": {
                    "message_id": 55,
                    "chat": { "id": 777888, "type": "private" },
                    "reply_to_message": { "message_id": 40 },
                    "text": "  응 지금 갈게!  "
                  }
                },
                {
                  "update_id": 1002,
                  "message": {
                    "message_id": 56,
                    "chat": { "id": -100999, "type": "supergroup" },
                    "text": "일반 대화"
                  }
                },
                {
                  "update_id": 1003,
                  "message": {
                    "message_id": 57,
                    "chat": { "id": 777888, "type": "private" }
                  }
                }
              ]
            }
        """.trimIndent()

        val parsed = TelegramApi.parseIncomingUpdates(json)
        assertEquals(2, parsed.size)

        assertEquals(1001L, parsed[0].updateId)
        assertEquals("777888", parsed[0].chatId)
        assertEquals(55L, parsed[0].messageId)
        assertEquals(40L, parsed[0].replyToMessageId)
        assertEquals("응 지금 갈게!", parsed[0].text)
        assertEquals("private", parsed[0].chatType)

        assertEquals(1002L, parsed[1].updateId)
        assertEquals("-100999", parsed[1].chatId)
        assertNull(parsed[1].replyToMessageId)
        assertEquals("supergroup", parsed[1].chatType)

        assertTrue(TelegramApi.parseIncomingUpdates("not valid json").isEmpty())
    }

    @Test
    fun replyActionRegistry_supportsMultiMessageIdsLatestUpdateAndChatIsolation() {
        val registry = ReplyActionRegistry(maxEntries = 3)
        val olderTarget = ReplyTarget(
            telegramChatId = "100",
            packageName = "com.kakao.talk",
            appName = "카카오톡",
            senderTitle = "철수",
            notificationKey = "0|com.kakao.talk|1|null|100",
            createdAtMillis = 1000L
        )
        val newerTarget = olderTarget.copy(createdAtMillis = 2000L)

        // Register photo + text message IDs for older notification, then newer notification on same room
        registry.register("100", listOf(10L, 11L), olderTarget)
        registry.register("100", listOf(12L), newerTarget)

        // Replying to the older message ID resolves to the latest PendingIntent for the same conversation key
        val resolvedFromPhoto = registry.findTarget("100", 10L)
        val resolvedFromText = registry.findTarget("100", 11L)
        assertNotNull(resolvedFromPhoto)
        assertEquals(2000L, resolvedFromPhoto?.createdAtMillis)
        assertEquals(2000L, resolvedFromText?.createdAtMillis)

        // Strict chatId isolation
        assertNull(registry.findTarget("999", 10L))

        // LRU eviction when exceeding maxEntries = 3 (10, 11, 12 currently stored; adding 13 evicts oldest)
        val otherRoom = olderTarget.copy(notificationKey = "other", createdAtMillis = 3000L)
        registry.register("100", listOf(13L), otherRoom)
        assertNotNull(registry.findTarget("100", 13L))
    }

    @Test
    fun telegramReplyRouter_enforcesAuthAndRoutesCorrectActions() {
        val registry = ReplyActionRegistry()
        val target = ReplyTarget(
            telegramChatId = "100",
            packageName = "com.kakao.talk",
            appName = "카카오톡",
            senderTitle = "영희",
            notificationKey = "room-1",
            createdAtMillis = 1000L
        )
        registry.register("100", listOf(42L), target)
        val authorized = setOf("100", "-100555")

        // Unauthorized chatId -> completely ignored
        val unauthorized = TelegramReplyRouter.route(
            IncomingTelegramReply(1L, "999", 10L, 42L, "해킹 시도", "private"),
            authorized,
            registry
        )
        assertEquals(ReplyRouteAction.Ignore, unauthorized)

        // Authorized swipe reply -> ExecuteReply
        val validReply = TelegramReplyRouter.route(
            IncomingTelegramReply(2L, "100", 11L, 42L, "오케이!", "private"),
            authorized,
            registry
        )
        assertTrue(validReply is ReplyRouteAction.ExecuteReply)
        assertEquals("오케이!", (validReply as ReplyRouteAction.ExecuteReply).replyText)
        assertEquals("영희", validReply.target.senderTitle)

        // Expired or non-replyable message ID -> SendFeedback
        val expiredReply = TelegramReplyRouter.route(
            IncomingTelegramReply(3L, "100", 12L, 9999L, "답장", "private"),
            authorized,
            registry
        )
        assertTrue(expiredReply is ReplyRouteAction.SendFeedback)

        // Direct text in private chat without reply -> SendFeedback guidance; /start ignored
        val directPrivate = TelegramReplyRouter.route(
            IncomingTelegramReply(4L, "100", 13L, null, "안녕하세요", "private"),
            authorized,
            registry
        )
        assertTrue(directPrivate is ReplyRouteAction.SendFeedback)

        val slashCmd = TelegramReplyRouter.route(
            IncomingTelegramReply(5L, "100", 14L, null, "/start", "private"),
            authorized,
            registry
        )
        assertEquals(ReplyRouteAction.Ignore, slashCmd)

        // Group chat normal message without swipe reply -> Ignore
        val groupChatter = TelegramReplyRouter.route(
            IncomingTelegramReply(6L, "-100555", 15L, null, "그룹 일반 대화", "supergroup"),
            authorized,
            registry
        )
        assertEquals(ReplyRouteAction.Ignore, groupChatter)
    }

    @Test
    fun notificationLogItem_serializesCanReplyAndKeepsLegacyDefault() {
        val item = NotificationLogItem(
            id = "rep-1",
            packageName = "com.kakao.talk",
            appName = "카카오톡",
            title = "친구",
            text = "안녕",
            formattedMessage = "📱 카카오톡\n📌 친구\n💬 안녕",
            chatId = "100",
            timestampMillis = 12345L,
            timeDisplay = "26-11-24 20:00:00",
            status = DeliveryStatus.SENT,
            canReply = true
        )
        val parsed = NotificationLogItem.parseList(NotificationLogItem.toJsonArrayString(listOf(item)))
        assertEquals(1, parsed.size)
        assertTrue(parsed[0].canReply)

        val legacy = NotificationLogItem.parseList(
            """[{"emoji":"🔔","app":"문자","message":"hi","time":"12:00","package":"com.android.mms"}]"""
        )
        assertFalse(legacy[0].canReply)
    }

    @Test
    fun replyEchoSuppressor_suppressesRepostedOriginalAndSelfReplyWithinWindow() {
        val tracker = ReplyEchoSuppressorTracker(windowMs = 15_000L)
        val pkg = "com.samsung.android.messaging"
        val key = "0|$pkg|101|null|1000"
        val sender = "유지엠씨 개발자 윤규보"
        val original = "사내 아이피 14.52.239.34 입니다."
        val reply = "일단 사내 ip만 제한해두면 될가요??"

        tracker.recordReplySent(
            notificationKey = key,
            packageName = pkg,
            senderTitle = sender,
            originalText = original,
            replyText = reply,
            nowMillis = 10_000L
        )

        // 1. Re-posted original incoming message 1 second later (screenshot scenario) -> suppressed
        assertTrue(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = original,
                nowMillis = 11_000L
            )
        )

        // 2. Re-posted user's own reply text (raw and prefixed) -> suppressed
        assertTrue(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = reply,
                nowMillis = 11_500L
            )
        )
        assertTrue(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = "나: $reply",
                nowMillis = 11_800L
            )
        )
        assertTrue(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = "Me: $reply",
                nowMillis = 11_900L
            )
        )

        // 3. Truncated preview matching originalText -> suppressed
        assertTrue(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = "사내 아이피 14.52.239.34...",
                nowMillis = 12_000L
            )
        )

        // 4. Notification key changed on re-post, but same package & senderTitle -> suppressed
        assertTrue(
            tracker.shouldSuppress(
                notificationKey = "0|$pkg|202|null|1000",
                packageName = pkg,
                title = sender,
                candidateText = original,
                nowMillis = 12_500L
            )
        )
    }

    @Test
    fun replyEchoSuppressor_allowsGenuineReplyOtherConversationExpiryAndCancel() {
        val tracker = ReplyEchoSuppressorTracker(windowMs = 15_000L)
        val pkg = "com.samsung.android.messaging"
        val key = "0|$pkg|101|null|1000"
        val sender = "유지엠씨 개발자 윤규보"
        val original = "사내 아이피 14.52.239.34 입니다."
        val reply = "일단 사내 ip만 제한해두면 될가요??"

        val id = tracker.recordReplySent(
            notificationKey = key,
            packageName = pkg,
            senderTitle = sender,
            originalText = original,
            rawNotificationText = "사내 아이피 14.52.239.34...",
            replyText = reply,
            nowMillis = 10_000L
        )

        // 5. Genuine fast reply from the other person 2 seconds later -> NOT suppressed
        assertFalse(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = "네 사내 IP만 제한해두시면 됩니다",
                nowMillis = 12_000L
            )
        )

        // 6. Different conversation in the same app -> NOT suppressed
        assertFalse(
            tracker.shouldSuppress(
                notificationKey = "0|$pkg|999|null|1000",
                packageName = pkg,
                title = "다른 거래처",
                candidateText = original,
                nowMillis = 12_000L
            )
        )

        // 7. Truncated rawNotificationText matches full enriched text within window -> suppressed
        assertTrue(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = original,
                nowMillis = 13_000L
            )
        )

        // 8. After 15s window expires -> NOT suppressed
        assertFalse(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = original,
                nowMillis = 25_000L
            )
        )

        // 9. cancelRecord after failed inline reply -> NOT suppressed even immediately
        val failedId = tracker.recordReplySent(
            notificationKey = key,
            packageName = pkg,
            senderTitle = sender,
            originalText = original,
            replyText = reply,
            nowMillis = 30_000L
        )
        assertTrue(id > 0L && failedId > id)
        tracker.cancelRecord(failedId)
        assertFalse(
            tracker.shouldSuppress(
                notificationKey = key,
                packageName = pkg,
                title = sender,
                candidateText = original,
                nowMillis = 30_100L
            )
        )
    }

    @Test
    fun replyActionRegistry_refreshActionPreservesOriginalTextAndUpdatesTimestamp() {
        val registry = ReplyActionRegistry()
        val notifKey = "0|com.samsung.android.messaging|77|null|100"
        val target = ReplyTarget(
            telegramChatId = "100",
            packageName = "com.samsung.android.messaging",
            appName = "메시지",
            senderTitle = "윤규보",
            notificationKey = notifKey,
            createdAtMillis = 1_000L,
            originalText = "원본 메시지 본문",
            rawNotificationText = "원본 메시지 미리보기"
        )
        val secondRecipientTarget = target.copy(telegramChatId = "200")

        registry.register("100", listOf(55L), target)
        registry.register("200", listOf(56L), secondRecipientTarget)

        registry.refreshActionForNotificationKey(
            notificationKey = notifKey,
            actionIntent = null,
            remoteInputs = emptyArray(),
            nowMillis = 5_500L
        )

        val updated1 = registry.findTarget("100", 55L)
        val updated2 = registry.findTarget("200", 56L)
        assertNotNull(updated1)
        assertNotNull(updated2)
        assertEquals(5_500L, updated1?.createdAtMillis)
        assertEquals(5_500L, updated2?.createdAtMillis)
        assertEquals("원본 메시지 본문", updated1?.originalText)
        assertEquals("원본 메시지 미리보기", updated1?.rawNotificationText)
    }

    @Test
    fun replyActionRegistry_hasAnyTargetsReflectsRegistrationAndClear() {
        val registry = ReplyActionRegistry()
        assertFalse(registry.hasAnyTargets())

        val target = ReplyTarget(
            telegramChatId = "100",
            packageName = "com.kakao.talk",
            appName = "카카오톡",
            senderTitle = "철수",
            notificationKey = "room-1",
            createdAtMillis = 1_000L
        )
        registry.register("100", listOf(10L), target)
        assertTrue(registry.hasAnyTargets())

        registry.clear()
        assertFalse(registry.hasAnyTargets())
    }

    @Test
    fun replyPollingPolicy_sleepsWhenEmptyOrIdleAndBacksOffOnErrors() {
        val policy = ReplyPollingPolicy()
        val base = 1_000_000L

        // No reply targets or no recent activity -> zero polling
        assertFalse(policy.plan(hasTargets = false, lastActivityMillis = base, nowMillis = base).shouldPoll)
        assertFalse(policy.plan(hasTargets = true, lastActivityMillis = 0L, nowMillis = base).shouldPoll)

        // Active window (< 20 min) -> 50s long-poll, 0ms post-poll delay
        val active = policy.plan(hasTargets = true, lastActivityMillis = base, nowMillis = base + 5 * 60_000L)
        assertTrue(active.shouldPoll)
        assertEquals(50, active.timeoutSeconds)
        assertEquals(0L, active.postPollDelayMs)

        // Warm window (20 min .. 2 hr) -> 50s long-poll, 20s post-poll pause
        val warm = policy.plan(hasTargets = true, lastActivityMillis = base, nowMillis = base + 30 * 60_000L)
        assertTrue(warm.shouldPoll)
        assertEquals(50, warm.timeoutSeconds)
        assertEquals(20_000L, warm.postPollDelayMs)

        // Idle (>= 2 hr) -> sleep cleanly
        val idle = policy.plan(hasTargets = true, lastActivityMillis = base, nowMillis = base + 2 * 60 * 60_000L)
        assertFalse(idle.shouldPoll)

        // Error backoff checks (401/404, 409 conflict, general/network)
        assertEquals(300_000L, policy.errorBackoffMs(401, 0))
        assertEquals(300_000L, policy.errorBackoffMs(404, 0))
        assertEquals(60_000L, policy.errorBackoffMs(409, 0))
        assertEquals(120_000L, policy.errorBackoffMs(409, 1))
        assertEquals(300_000L, policy.errorBackoffMs(409, 2))
        assertEquals(300_000L, policy.errorBackoffMs(409, 10))
        assertEquals(10_000L, policy.errorBackoffMs(0, 0))
        assertEquals(30_000L, policy.errorBackoffMs(0, 1))
        assertEquals(60_000L, policy.errorBackoffMs(0, 2))
        assertEquals(180_000L, policy.errorBackoffMs(0, 3))
        assertEquals(300_000L, policy.errorBackoffMs(0, 4))
        assertEquals(300_000L, policy.errorBackoffMs(500, 99))
    }
}
