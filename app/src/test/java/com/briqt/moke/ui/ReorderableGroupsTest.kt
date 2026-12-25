// Copyright (C) 2026 Moke contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package com.briqt.moke.ui

import android.app.Application
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.dp
import androidx.core.view.allViews
import androidx.test.core.app.ApplicationProvider
import com.briqt.moke.R
import com.briqt.moke.ui.theme.MokeTheme
import java.time.Duration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReorderableGroupsTest {
    private fun SemanticsNode.label(): String =
        config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun render(content: @Composable () -> Unit, assert: (List<SemanticsNode>) -> Unit) {
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            controller.get().setContent { MokeTheme { content() } }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500))
            val root = controller.get().window.decorView.allViews.filterIsInstance<RootForTest>().single()
            repeat(8) {
                Snapshot.sendApplyNotifications()
                shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(32))
                root.measureAndLayoutForTest()
            }
            root.updateSemanticsForTest()
            fun collect(node: SemanticsNode): List<SemanticsNode> = listOf(node) + node.children.flatMap(::collect)
            assert(collect(root.semanticsOwner.unmergedRootSemanticsNode))
        } finally {
            controller.pause().stop().destroy()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h892dp")
    fun headerlessGroupsOmitHeadersIgnoreCollapseAndForceHeaderWhenFooterPresent() {
        val groups = listOf(
            ReorderGroup("h1", listOf("s1"), label = "host-1", showHeader = false),
            ReorderGroup("h2", listOf("s2"), label = "host-2", showHeader = false),
            ReorderGroup("h3", listOf("s3"), label = "host-3", showHeader = false),
        )
        render({
            ReorderableGroups(
                groups = groups,
                itemKey = { it },
                collapsed = setOf("h1"),
                onReorderItems = { _, _ -> },
                onItemHold = {},
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.fillMaxSize(),
                header = { group, _, _ ->
                    Box(Modifier.fillMaxWidth().height(48.dp)) { Text("hdr:${group.label}") }
                },
                footer = { group ->
                    if (group.key == "h3") {
                        { Box(Modifier.fillMaxWidth().height(44.dp)) { Text("ftr:${group.label}") } }
                    } else null
                },
                attached = { item ->
                    if (item == "s2") {
                        { Box(Modifier.fillMaxWidth().height(40.dp)) { Text("att:$item") } }
                    } else null
                },
            ) { item, _, _ ->
                Box(Modifier.fillMaxWidth().height(64.dp)) { Text("row:$item") }
            }
        }) { nodes ->
            val labels = nodes.map { it.label() }.filter { it.isNotEmpty() }
            assertTrue("h1 must not render header", "hdr:host-1" !in labels)
            assertTrue("h2 must not render header", "hdr:host-2" !in labels)
            assertTrue("h3 has footer so its header must render", "hdr:host-3" in labels)
            assertTrue("headerless h1 must remain visible even if its key is in collapsed", "row:s1" in labels)
            assertTrue("attached content must render below s2", "att:s2" in labels)
            assertTrue("footer must render for h3", "ftr:host-3" in labels)

            val s2 = nodes.first { it.label() == "row:s2" }
            val att = nodes.first { it.label() == "att:s2" }
            assertTrue("attached content sits below its item", att.boundsInRoot.top >= s2.boundsInRoot.bottom)
        }
    }

    @Test
    @Config(qualifiers = "w1024dp-h800dp")
    fun twoColumnLayoutBreaksRowAfterHeaderedGroupAndSpansFooterFullWidth() {
        val groups = listOf(
            ReorderGroup("web", listOf("s1", "s2", "s3"), label = "web-01", showHeader = true),
            ReorderGroup("nas", listOf("s4"), label = "nas", showHeader = false),
            ReorderGroup("db", listOf("s5"), label = "db-01", showHeader = false),
        )
        render({
            ReorderableGroups(
                groups = groups,
                itemKey = { it },
                onReorderItems = { _, _ -> },
                onItemHold = {},
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.fillMaxSize(),
                header = { group, _, _ ->
                    Box(Modifier.fillMaxWidth().height(48.dp)) { Text("hdr:${group.label}") }
                },
                footer = { group ->
                    if (group.key == "web") {
                        { Box(Modifier.fillMaxWidth().height(44.dp)) { Text("ftr:${group.label}") } }
                    } else null
                },
            ) { item, _, _ ->
                Box(Modifier.fillMaxWidth().height(64.dp)) { Text("row:$item") }
            }
        }) { nodes ->
            val header = nodes.first { it.label() == "hdr:web-01" }.boundsInRoot
            val s1 = nodes.first { it.label() == "row:s1" }.boundsInRoot
            val s2 = nodes.first { it.label() == "row:s2" }.boundsInRoot
            val s3 = nodes.first { it.label() == "row:s3" }.boundsInRoot
            val footer = nodes.first { it.label() == "ftr:web-01" }.boundsInRoot
            val s4 = nodes.first { it.label() == "row:s4" }.boundsInRoot
            val s5 = nodes.first { it.label() == "row:s5" }.boundsInRoot

            // Two columns: s1 and s2 sit side by side.
            assertEquals(s1.top, s2.top, 2f)
            assertTrue(s2.left > s1.left)

            // Footer spans full width below s3.
            assertTrue(footer.top >= s3.bottom)
            assertEquals(header.width, footer.width, 20f)

            // Standalone headerless hosts sit below web-01 (never in col 1 beside s3) and pair cleanly side by side.
            assertTrue("s4 must start below web-01 footer", s4.top > footer.bottom)
            assertEquals("s4 and s5 sit side by side in two columns", s4.top, s5.top, 2f)
            assertTrue(s5.left > s4.left)
        }
    }

    @Test
    @Config(qualifiers = "w1024dp-h800dp")
    fun twoColumnLayoutBreaksRowAfterOddHeaderedGroupWithoutFooter() {
        val groups = listOf(
            ReorderGroup("web", listOf("s1", "s2", "s3"), label = "web-01", showHeader = true),
            ReorderGroup("nas", listOf("s4"), label = "nas", showHeader = false),
        )
        render({
            ReorderableGroups(
                groups = groups,
                itemKey = { it },
                onReorderItems = { _, _ -> },
                onItemHold = {},
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.fillMaxSize(),
                header = { group, _, _ ->
                    Box(Modifier.fillMaxWidth().height(48.dp)) { Text("hdr:${group.label}") }
                },
            ) { item, _, _ ->
                Box(Modifier.fillMaxWidth().height(64.dp)) { Text("row:$item") }
            }
        }) { nodes ->
            val s3 = nodes.first { it.label() == "row:s3" }.boundsInRoot
            val s4 = nodes.first { it.label() == "row:s4" }.boundsInRoot
            assertTrue("headerless nas must start on a new row below odd headered web-01", s4.top > s3.bottom)
        }
    }

    @Test
    @Config(qualifiers = "w412dp-h892dp")
    fun collapsedGroupHeaderShowsAttentionMarkOnlyWhenCollapsedAndWanted() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val needAttention = app.getString(R.string.sessions_need_you)
        fun descriptions(nodes: List<SemanticsNode>): List<String> =
            nodes.flatMap { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }

        render({
            GroupHeaderRow(
                name = "web-01",
                count = 2,
                collapsed = true,
                onToggle = {},
                dragHandle = Modifier,
                dragging = false,
                wanted = true,
            )
        }) { nodes ->
            assertTrue("collapsed wanted header must expose attention mark", needAttention in descriptions(nodes))
        }

        render({
            GroupHeaderRow(
                name = "web-01",
                count = 2,
                collapsed = false,
                onToggle = {},
                dragHandle = Modifier,
                dragging = false,
                wanted = true,
            )
        }) { nodes ->
            assertTrue("expanded header must not show attention mark", needAttention !in descriptions(nodes))
        }

        render({
            GroupHeaderRow(
                name = "web-01",
                count = 2,
                collapsed = true,
                onToggle = {},
                dragHandle = Modifier,
                dragging = false,
                wanted = false,
            )
        }) { nodes ->
            assertTrue("collapsed header without wanted sessions must not show attention mark", needAttention !in descriptions(nodes))
        }
    }

    @Test
    fun aListThatStartsAtAnItemShowsTheOneBeforeIt() {
        val groups = listOf(
            ReorderGroup("h1", listOf("a", "b")), ReorderGroup("h2", listOf("c"), showHeader = false),
            ReorderGroup("h3", listOf("d"), showHeader = false), ReorderGroup("h4", listOf("e", "f")),
        )
        // header a b footer | line c | header d footer | header e f
        fun at(item: String, vararg collapsed: String) = groups.indexInGrid(item, { it }, collapsed.toSet(), headed = true) { it.key == "h1" || it.key == "h3" }
        assertEquals(listOf(0, 1, 4, 6, 9, 10), "abcdef".map { at(it.toString()) })
        assertEquals("a group that is closed has its header only", 6, at("e", "h1"))
        assertEquals("and does not show what is in it", 0, at("a", "h1"))
        assertEquals(0, at("gone"))
    }
}
