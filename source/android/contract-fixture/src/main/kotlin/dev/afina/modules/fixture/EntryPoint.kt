package dev.afina.modules.fixture

import dev.afina.core.integrations.BuiltinModule
import dev.afina.core.integrations.ModuleFactory
import dev.afina.core.integrations.ModuleHost
import dev.afina.core.integrations.ModuleManifest
import dev.afina.core.integrations.ToolCallContext
import dev.afina.core.integrations.ToolCallResult
import dev.afina.core.integrations.ToolManifest

/**
 * Minimal module compiled by CI on every core build. It exercises the public
 * SDK surface and the additive contract v1.1 fields without shipping a real
 * feature; if the SDK/source contract stops compiling, the build fails.
 */
class EntryPoint : ModuleFactory {
    override fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule =
        FixtureModule(manifest)
}

class FixtureModule(override val manifest: ModuleManifest) : BuiltinModule {
    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult =
        ToolCallResult(
            ok = true,
            text = "ok",
            displayText = "ok",
            modelText = "fixture",
        )
}
