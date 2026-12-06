package com.smashsms

import com.smashsms.data.MmsMediaBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class MmsMediaBackupTest {

    @Test
    fun manifestSerializeAndParseRoundTripsMultiPartAndMultiLineFields() {
        val manifest = MmsMediaBackup.MmsBackupManifest(
            sender = "+15550101234",
            addresses = listOf(
                MmsMediaBackup.BackedUpAddress(address = "+15550101234", type = 137, charset = 106),
                MmsMediaBackup.BackedUpAddress(address = "+15550105678", type = 151, charset = 106),
                MmsMediaBackup.BackedUpAddress(address = "+15550109999", type = 130, charset = 106),
            ),
            parts = listOf(
                MmsMediaBackup.BackedUpPart(
                    seq = 0,
                    contentType = "text/plain",
                    charset = 106,
                    name = "text_0.txt",
                    contentId = "<text_0>",
                    contentLocation = "text_0.txt",
                    text = "Line 1|with pipe\nLine 2",
                    fileName = null,
                ),
                MmsMediaBackup.BackedUpPart(
                    seq = 1,
                    contentType = "image/jpeg",
                    charset = 0,
                    name = "photo.jpg",
                    contentId = "<img_1>",
                    contentLocation = "photo.jpg",
                    text = null,
                    fileName = "part_0.jpg",
                ),
                MmsMediaBackup.BackedUpPart(
                    seq = 2,
                    contentType = "video/mp4",
                    charset = 0,
                    name = "clip.mp4",
                    contentId = "<vid_2>",
                    contentLocation = "clip.mp4",
                    text = null,
                    fileName = "part_1.mp4",
                ),
            ),
        )

        val serialized = manifest.serialize()
        val parsed = MmsMediaBackup.MmsBackupManifest.parse(serialized)
        assertNotNull(parsed)
        assertEquals(manifest, parsed)
    }

    @Test
    fun resolveThreadRecipientsExcludesSelfOnOneToOneAndIncludesAllRemoteOnGroupMms() {
        val oneToOneAddresses = listOf(
            MmsMediaBackup.BackedUpAddress(address = "+15550101234", type = 137),
            MmsMediaBackup.BackedUpAddress(address = "+15550100000", type = 151),
        )
        assertEquals(
            listOf("+15550101234"),
            MmsMediaBackup.resolveThreadRecipients(
                sender = "+15550101234",
                addresses = oneToOneAddresses,
                selfNumbers = setOf("+15550100000"),
            ),
        )

        val groupAddresses = listOf(
            MmsMediaBackup.BackedUpAddress(address = "+15550101234", type = 137),
            MmsMediaBackup.BackedUpAddress(address = "+15550100000", type = 151),
            MmsMediaBackup.BackedUpAddress(address = "+15550105678", type = 151),
            MmsMediaBackup.BackedUpAddress(address = "(555) 010-5678", type = 130),
        )
        assertEquals(
            listOf("+15550101234", "+15550105678"),
            MmsMediaBackup.resolveThreadRecipients(
                sender = "+15550101234",
                addresses = groupAddresses,
                selfNumbers = setOf("+15550100000"),
            ),
        )
    }
}
