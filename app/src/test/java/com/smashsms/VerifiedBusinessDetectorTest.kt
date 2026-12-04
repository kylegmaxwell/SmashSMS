package com.smashsms

import com.smashsms.filter.VerifiedBusinessDetector
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VerifiedBusinessDetectorTest {

    @Test
    fun detectsVerifiedBusinessFromMapiConversationKind6() {
        assertTrue(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = null,
                senderDisplay = "Tax Service Alerts",
                mapiConversationKind = VerifiedBusinessDetector.CONVERSATION_KIND_BUSINESS,
            ),
        )
        // Even if a sender number or numeric label were attached, code=6 marks a business thread.
        assertTrue(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = "+15550101234",
                senderDisplay = "Carrier Notifications",
                mapiConversationKind = 6,
            ),
        )
    }

    @Test
    fun detectsNamedNonNumberRcsBusinessWithoutMapiCode() {
        assertTrue(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = null,
                senderDisplay = "Department Store",
                mapiConversationKind = null,
            ),
        )
        assertTrue(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = null,
                senderDisplay = "Corner Pharmacy",
                mapiConversationKind = 1,
            ),
        )
    }

    @Test
    fun detectsRbmAgentAddresses() {
        assertTrue(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = "corner_pharmacy_1234_agent@rbm.goog",
                senderDisplay = "corner_pharmacy_1234_agent@rbm.goog",
                mapiConversationKind = null,
            ),
        )
        assertTrue(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = null,
                senderDisplay = "TAX_SERVICE_ALERTS_AGENT@RBM.GOOG",
                mapiConversationKind = 1,
            ),
        )
        assertTrue(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = "tax_service_alerts_agent@rbm.goog",
                senderDisplay = "Tax Service Alerts",
                mapiConversationKind = null,
            ),
        )
    }

    @Test
    fun rejectsPhoneNumbersShortCodesAndMissingSenders() {
        assertFalse(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = "+15550192834",
                senderDisplay = "+1 (555) 019-2834",
                mapiConversationKind = 1,
            ),
        )
        assertFalse(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = "+15550192834",
                senderDisplay = "Some Name",
                mapiConversationKind = null,
            ),
        )
        assertFalse(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = null,
                senderDisplay = "329717",
                mapiConversationKind = null,
            ),
        )
        assertFalse(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = null,
                senderDisplay = "(555) 014-5678",
                mapiConversationKind = 1,
            ),
        )
        assertFalse(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = null,
                senderDisplay = null,
                mapiConversationKind = null,
            ),
        )
        assertFalse(
            VerifiedBusinessDetector.isVerifiedBusiness(
                senderNumber = null,
                senderDisplay = "Unknown",
                mapiConversationKind = null,
            ),
        )
    }
}
