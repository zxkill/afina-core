package dev.afina.core.integrations

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeFeedProvider(
    override val feedId: String = "mail",
    override val readTool: String = "email_summary",
    var result: (String, Long, String?) -> List<FeedEntry>? = { _, _, _ ->
        listOf(FeedEntry("m1", "Письмо от банка", 1_000L, "morning"))
    },
) : BuiltinModule, FeedProvider {
    override val manifest = ModuleManifest(
        id = "email", name = "Почта", version = "1.0.0", permissions = listOf("email.read"),
        tools = listOf(ToolManifest(name = readTool, confirmation = "never")),
    )
    override suspend fun execute(context: ToolCallContext, tool: ToolManifest) =
        ToolCallResult.failure("unused", "unused")

    override fun fetch(user: String, since: Long, ref: String?): List<FeedEntry>? = result(user, since, ref)
}

private fun feedManifest(id: String, permissions: List<String>) = ModuleManifest(
    id = id, name = id, version = "1.0.0", permissions = permissions,
    tools = listOf(ToolManifest(name = "${id}_read", confirmation = "never")),
)

private fun registeredFeed(provider: BuiltinModule = FakeFeedProvider()): RegisteredModule {
    val manifest = ModuleManifests.requireValid(provider.manifest)
    return RegisteredModule(manifest, provider, manifest.tools.map {
        ToolDescriptor(manifest.id, it, manifest, dev.afina.core.model.Risk.LOW, 5000, false)
    })
}

class CoreFeedTest {
    private class Fixture(
        var owners: List<RegisteredModule> = listOf(registeredFeed()),
        var consumerEnabled: Boolean = true,
        var ownerEnabled: Boolean = true,
        var readAllowed: Boolean = true,
        var locked: Boolean = false,
        var now: Long = 5_000L,
    ) {
        val consumer = feedManifest("routines", listOf("routines.read", "feed.mail"))
        var consumersQueried = 0
        var ownersQueried = 0
        fun feeds(currentConsumer: ModuleManifest = consumer): ModuleFeeds {
            val router = RuntimeFeeds(
                modules = { owners },
                module = { id -> owners.firstOrNull { it.manifest.id == id } },
                enabled = { user, id ->
                    assertEquals("owner", user)
                    if (id == consumer.id) {
                        consumersQueried++
                        consumerEnabled
                    } else {
                        ownersQueried++
                        ownerEnabled
                    }
                },
                allowed = { user, tool ->
                    assertEquals("owner", user)
                    tool == "email:email_summary" && readAllowed
                },
                locked = { locked },
                now = { now },
            )
            // The real loader scopes the host with the signed manifest.
            return router.forModule(currentConsumer)
        }
    }

    @Test
    fun allowedReadIsOwnerScopedAndReadOnly() {
        val f = Fixture()
        val entries = f.feeds().read("owner", "mail", 500L, null)
        assertEquals(listOf("m1"), entries?.map { it.ref })
        assertEquals("Письмо от банка", entries?.single()?.text)
        assertTrue(f.consumersQueried > 0 && f.ownersQueried > 0)

        val missing = f.feeds().read("owner", "mail", 500L, "m1")
        assertEquals(listOf("m1"), missing?.map { it.ref })
    }

    @Test
    fun permissionEnabledToolLockAndValidationFailClosed() {
        val f = Fixture()
        assertNull("consumer must declare feed.<source>", f.feeds(feedManifest("routines", listOf("routines.read"))).read("owner", "mail", 500L, null))
        assertNull("unknown source", f.feeds().read("owner", "plans", 500L, null))
        assertNull("negative since", f.feeds().read("owner", "mail", -1L, null))
        assertNull("invalid ref", f.feeds().read("owner", "mail", 500L, "../secret"))
        assertNull("blank user", f.feeds().read(" ", "mail", 500L, null))

        f.consumerEnabled = false
        assertNull(f.feeds().read("owner", "mail", 500L, null))
        f.consumerEnabled = true
        f.ownerEnabled = false
        assertNull(f.feeds().read("owner", "mail", 500L, null))
        f.ownerEnabled = true
        f.readAllowed = false
        assertNull(f.feeds().read("owner", "mail", 500L, null))
        f.readAllowed = true
        f.locked = true
        assertNull(f.feeds().read("owner", "mail", 500L, null))
        f.locked = false
        assertEquals(1, f.feeds().read("owner", "mail", 500L, null)?.size)
    }

    @Test
    fun providerIdentityAndAvailabilityAreCheckedBeforeAndAfterFetch() {
        val f = Fixture()
        val provider = FakeFeedProvider()
        f.owners = listOf(registeredFeed(provider))
        provider.result = { _, _, _ -> null }
        assertNull("unavailable source", f.feeds().read("owner", "mail", 500L, null))

        provider.result = { _, _, _ -> error("network secret token=abc") }
        assertNull("exceptions become unavailable without leaking", f.feeds().read("owner", "mail", 500L, null))

        provider.result = { _, _, _ ->
            f.owners = listOf(registeredFeed(FakeFeedProvider()))
            listOf(FeedEntry("m1", "Письмо", 4_000L))
        }
        assertNull("module replaced during fetch", f.feeds().read("owner", "mail", 500L, null))

        f.owners = listOf(registeredFeed(provider))
        provider.result = { _, _, _ ->
            f.locked = true
            listOf(FeedEntry("m1", "Письмо", 4_000L))
        }
        assertNull("lock changed during fetch", f.feeds().read("owner", "mail", 500L, null))
        f.locked = false

        f.owners = listOf(registeredFeed(provider), registeredFeed(FakeFeedProvider(feedId = "mail", readTool = "other")))
        provider.result = { _, _, _ -> listOf(FeedEntry("m1", "Письмо", 4_000L)) }
        assertNull("ambiguous owner", f.feeds().read("owner", "mail", 500L, null))
    }

    @Test
    fun malformedAndOversizedProjectionsAreRejected() {
        val f = Fixture()
        val provider = (f.owners.single().builtin as FakeFeedProvider)
        fun assertRejected(label: String, entries: List<FeedEntry>?, ref: String? = null) {
            provider.result = { _, _, _ -> entries }
            assertNull(label, f.feeds().read("owner", "mail", 500L, ref))
        }
        assertRejected("too many", (1..101).map { FeedEntry("m$it", "Текст", 4_000L) })
        assertRejected("bad ref", listOf(FeedEntry("bad/ref", "Текст", 4_000L)))
        assertRejected("blank text", listOf(FeedEntry("m1", "  ", 4_000L)))
        assertRejected("long text", listOf(FeedEntry("m1", "x".repeat(401), 4_000L)))
        assertRejected("future", listOf(FeedEntry("m1", "Текст", 20_000L)))
        assertRejected("bad topic", listOf(FeedEntry("m1", "Текст", 4_000L, topic = "bad/topic")))
        assertRejected("duplicate", listOf(FeedEntry("m1", "a", 4_000L), FeedEntry("m1", "b", 3_000L)))
        assertRejected("mismatched ref", listOf(FeedEntry("m2", "Текст", 4_000L)), ref = "m1")
        assertRejected("multiple on ref", listOf(FeedEntry("m1", "a", 4_000L), FeedEntry("m1", "b", 3_000L)), ref = "m1")
        provider.result = { _, _, _ -> listOf(FeedEntry("m1", "x".repeat(400), 5_000L, "mail.topic-1")) }
        assertEquals(1, f.feeds().read("owner", "mail", 500L, null)?.size)
    }
}
