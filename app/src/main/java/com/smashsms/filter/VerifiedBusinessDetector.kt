package com.smashsms.filter

import android.content.pm.ShortcutInfo

object VerifiedBusinessDetector {
    const val EXTRA_MAPI_CONVERSATION_KIND = "mapi_conversation_kind"
    const val CONVERSATION_KIND_BUSINESS = 6
    private const val RBM_DOMAIN_SUFFIX = "@rbm.goog"

    /**
     * Extracts Google Messages' `mapi_conversation_kind` integer from a conversation [ShortcutInfo]
     * intent extras if exposed by the system. Returns null when unavailable.
     */
    fun extractMapiConversationKind(shortcutInfo: ShortcutInfo?): Int? {
        val intents = shortcutInfo?.intents ?: return null
        for (intent in intents) {
            val extras = intent.extras ?: continue
            if (!extras.containsKey(EXTRA_MAPI_CONVERSATION_KIND)) continue
            val asInt = extras.getInt(EXTRA_MAPI_CONVERSATION_KIND, -1)
            if (asInt >= 0) return asInt
            val asLong = extras.getLong(EXTRA_MAPI_CONVERSATION_KIND, -1L)
            if (asLong >= 0L) return asLong.toInt()
        }
        return null
    }

    /**
     * Heuristic check for Verified Business / RBM senders.
     *
     * Matches when:
     * 1. Google Messages shortcut metadata marks the thread as a business conversation
     *    (`mapi_conversation_kind == 6`), OR
     * 2. Sender address is an RBM agent JID (`*@rbm.goog`), OR
     * 3. No numeric phone number (`tel:` URI) is present and [senderDisplay] is a non-numeric
     *    name (such as "Tax Service Alerts" or "Corner Pharmacy").
     */
    fun isVerifiedBusiness(
        senderNumber: String?,
        senderDisplay: String?,
        mapiConversationKind: Int? = null,
    ): Boolean {
        if (mapiConversationKind == CONVERSATION_KIND_BUSINESS) {
            return true
        }
        if (isRbmAgentAddress(senderNumber) || isRbmAgentAddress(senderDisplay)) {
            return true
        }
        if (!senderNumber.isNullOrBlank()) {
            return false
        }
        val display = senderDisplay?.trim().orEmpty()
        if (display.isEmpty() || display.equals("Unknown", ignoreCase = true)) {
            return false
        }
        return !ContactChecker.looksLikePhoneNumber(display)
    }

    internal fun isRbmAgentAddress(value: String?): Boolean {
        val trimmed = value?.trim().orEmpty()
        return trimmed.endsWith(RBM_DOMAIN_SUFFIX, ignoreCase = true)
    }
}
