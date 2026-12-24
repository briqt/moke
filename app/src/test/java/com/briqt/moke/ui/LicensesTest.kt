package com.briqt.moke.ui

import androidx.test.core.app.ApplicationProvider
import android.content.Context
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class LicensesTest {
    @Test
    fun wrappedLinesJoinButListsAndShortLinesStay() {
        val notice = parseNotices(
            """
            == one 1.0, two 2.0 ==

            Copyright (c) 2015 Someone with a rather long name and address
            Copyright (c) 2016 Another

            Permission is hereby granted, free of charge, to any person
            obtaining a copy of this software, provided that you
              (a) keep the notice; and
              (b) do so in every copy.

            == three 3.0 ==

            Terms
            """.trimIndent(),
        )
        assertEquals(listOf("one 1.0, two 2.0", "three 3.0"), notice.map { it.names })
        assertEquals("Terms", notice[1].text)
        assertEquals(
            listOf(
                "Copyright (c) 2015 Someone with a rather long name and address\nCopyright (c) 2016 Another",
                "Permission is hereby granted, free of charge, to any person obtaining a copy of this software, " +
                    "provided that you\n(a) keep the notice; and\n(b) do so in every copy.",
            ),
            noticeParagraphs(notice[0].text),
        )
    }

    @Test
    fun anUnreadableFileLeavesTheOthersInPlace() {
        val groups = readNotices { path ->
            when (path) {
                "notices/rust.txt" -> throw IOException("damaged")
                "notices/go.txt" -> "no heading".byteInputStream()
                else -> "== $path ==\n\nTerms\n".byteInputStream()
            }
        }
        assertEquals(NOTICE_FILES.map { it.first }, groups.map { it.first })
        assertEquals(listOf(1, 1, 0, 0, 1), groups.map { it.second.size })
    }

    @Test
    fun everyBundledFileListsItsComponents() {
        val assets = ApplicationProvider.getApplicationContext<Context>().assets
        // One component of each file, and a holder that its text must name.
        val expected = listOf(
            "Moke Terminal" to "briqt and contributors",
            "libghostty-vt" to "Mitchell Hashimoto",
            "aws-lc-sys" to "Joshua E. Hill",
            "github.com/tailscale/wireguard-go" to "WireGuard LLC",
            "dompurify" to "Cure53",
        )
        readNotices(assets::open).zip(expected) { (_, notices), (name, holder) ->
            assertTrue(notices.all { noticeParagraphs(it.text).isNotEmpty() })
            assertTrue(name, notices.any { name in it.names && holder in it.text })
        }
    }
}
