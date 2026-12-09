package com.smashsms.filter

import com.smashsms.data.AllowedKeyword
import com.smashsms.data.AllowedSender
import com.smashsms.data.CustomKeyword
import com.smashsms.service.NotificationGatekeeper

object MessageFilterEvaluator {

    enum class Outcome {
        BLOCKED,
        ALLOWED,
    }

    enum class AllowReason(val label: String) {
        SAVED_CONTACT("Saved Contact"),
        VERIFIED_BUSINESS("Verified Business"),
        ALLOWED_SENDER("Allowed Sender"),
        ALLOWED_KEYWORD("Allowed Keyword"),
        NO_RULE_MATCHED("No rule matched"),
        EMPTY_CONTENT("Empty content"),
    }

    data class FilterInput(
        val senderNumber: String? = null,
        val senderDisplay: String? = null,
        val notificationBody: String? = null,
        val telephonyBody: String? = null,
        val hasImage: Boolean = false,
        val allowUnknownImageBlock: Boolean = true,
        val mapiConversationKind: Int? = null,
    )

    data class FilterConfig(
        val allowVerifiedBusinesses: Boolean,
        val blockUnknownImages: Boolean,
        val allowedSenders: List<AllowedSender>,
        val allowedKeywords: List<AllowedKeyword>,
        val customKeywords: List<CustomKeyword>,
        val isContact: (senderNumber: String?, senderDisplay: String?) -> Boolean,
    )

    data class TelephonyFallbackMatch(
        val messageId: Long,
        val sender: String,
        val body: String,
        val timestamp: Long,
        val isMms: Boolean,
        val hasImage: Boolean = false,
        val allowUnknownImageBlock: Boolean = true,
    )

    sealed interface EvaluationResult {
        val outcome: Outcome
        val resolvedSender: String
        val inspectedBody: String
        val usedTelephonyFallback: Boolean

        data class Blocked(
            val matchedRule: String,
            override val resolvedSender: String,
            override val inspectedBody: String,
            override val usedTelephonyFallback: Boolean,
            val hasImage: Boolean,
            val fallbackMatch: TelephonyFallbackMatch? = null,
        ) : EvaluationResult {
            override val outcome: Outcome = Outcome.BLOCKED
        }

        data class Allowed(
            val reason: AllowReason,
            val detail: String,
            override val resolvedSender: String,
            override val inspectedBody: String,
            override val usedTelephonyFallback: Boolean,
        ) : EvaluationResult {
            override val outcome: Outcome = Outcome.ALLOWED
        }
    }

    fun evaluateSync(
        input: FilterInput,
        config: FilterConfig,
    ): EvaluationResult {
        val resolvedSender = input.senderNumber?.trim()?.takeIf { it.isNotEmpty() }
            ?: input.senderDisplay?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Unknown"

        val rawBody = input.telephonyBody ?: input.notificationBody.orEmpty()
        val normalizedBody = rawBody.ifBlank {
            if (input.hasImage) NotificationGatekeeper.IMAGE_ATTACHMENT_PLACEHOLDER else ""
        }

        if (config.isContact(input.senderNumber, input.senderDisplay)) {
            return EvaluationResult.Allowed(
                reason = AllowReason.SAVED_CONTACT,
                detail = AllowReason.SAVED_CONTACT.label,
                resolvedSender = resolvedSender,
                inspectedBody = normalizedBody,
                usedTelephonyFallback = false,
            )
        }

        if (config.allowVerifiedBusinesses &&
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = input.senderNumber,
                senderDisplay = input.senderDisplay,
                mapiConversationKind = input.mapiConversationKind,
            )
        ) {
            return EvaluationResult.Allowed(
                reason = AllowReason.VERIFIED_BUSINESS,
                detail = AllowReason.VERIFIED_BUSINESS.label,
                resolvedSender = resolvedSender,
                inspectedBody = normalizedBody,
                usedTelephonyFallback = false,
            )
        }

        val isAllowedSender = config.allowedSenders.any {
            it.matches(input.senderNumber) || it.matches(input.senderDisplay)
        }
        if (isAllowedSender) {
            return EvaluationResult.Allowed(
                reason = AllowReason.ALLOWED_SENDER,
                detail = AllowReason.ALLOWED_SENDER.label,
                resolvedSender = resolvedSender,
                inspectedBody = normalizedBody,
                usedTelephonyFallback = false,
            )
        }

        if (normalizedBody.isBlank()) {
            return EvaluationResult.Allowed(
                reason = AllowReason.EMPTY_CONTENT,
                detail = AllowReason.EMPTY_CONTENT.label,
                resolvedSender = resolvedSender,
                inspectedBody = "",
                usedTelephonyFallback = false,
            )
        }

        val senderForKeyword = input.senderDisplay?.trim()?.takeIf { it.isNotEmpty() } ?: resolvedSender
        if (SpamDetector.isAllowedByKeyword(rawBody, senderForKeyword, config.allowedKeywords)) {
            return EvaluationResult.Allowed(
                reason = AllowReason.ALLOWED_KEYWORD,
                detail = AllowReason.ALLOWED_KEYWORD.label,
                resolvedSender = resolvedSender,
                inspectedBody = normalizedBody,
                usedTelephonyFallback = false,
            )
        }

        val match = SpamDetector.detect(rawBody, config.customKeywords, config.allowedKeywords)
        val matchedRule = when {
            match.isSpam -> match.matchedRule ?: "Unknown"
            config.blockUnknownImages && input.hasImage && input.allowUnknownImageBlock ->
                SpamDetector.RULE_UNKNOWN_IMAGE
            else -> null
        }

        if (matchedRule != null) {
            return EvaluationResult.Blocked(
                matchedRule = matchedRule,
                resolvedSender = resolvedSender,
                inspectedBody = normalizedBody,
                usedTelephonyFallback = false,
                hasImage = input.hasImage,
            )
        }

        return EvaluationResult.Allowed(
            reason = AllowReason.NO_RULE_MATCHED,
            detail = AllowReason.NO_RULE_MATCHED.label,
            resolvedSender = resolvedSender,
            inspectedBody = normalizedBody,
            usedTelephonyFallback = false,
        )
    }

    suspend fun evaluate(
        input: FilterInput,
        config: FilterConfig,
        fetchTelephonyFallback: (suspend () -> TelephonyFallbackMatch?)? = null,
    ): EvaluationResult {
        val initial = evaluateSync(input, config)
        if (initial is EvaluationResult.Blocked) {
            return initial
        }
        val allowed = initial as EvaluationResult.Allowed
        val canFallback = input.telephonyBody == null &&
            fetchTelephonyFallback != null &&
            (allowed.reason == AllowReason.NO_RULE_MATCHED || allowed.reason == AllowReason.EMPTY_CONTENT)
        if (!canFallback) {
            return initial
        }

        val fallback = fetchTelephonyFallback() ?: return initial
        val fallbackSenderNumber = input.senderNumber?.takeIf { it.isNotBlank() }
            ?: fallback.sender.takeIf { ContactChecker.looksLikePhoneNumber(it) }
        val fallbackSenderDisplay = input.senderDisplay?.takeIf { it.isNotBlank() } ?: fallback.sender

        val fallbackInput = FilterInput(
            senderNumber = fallbackSenderNumber,
            senderDisplay = fallbackSenderDisplay,
            notificationBody = input.notificationBody,
            telephonyBody = fallback.body,
            hasImage = input.hasImage || fallback.hasImage,
            allowUnknownImageBlock = fallback.allowUnknownImageBlock,
            mapiConversationKind = input.mapiConversationKind,
        )
        return when (val fallbackResult = evaluateSync(fallbackInput, config)) {
            is EvaluationResult.Blocked -> fallbackResult.copy(
                usedTelephonyFallback = true,
                fallbackMatch = fallback,
            )
            is EvaluationResult.Allowed -> fallbackResult.copy(
                usedTelephonyFallback = true,
            )
        }
    }
}
