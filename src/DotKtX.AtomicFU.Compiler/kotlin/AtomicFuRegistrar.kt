@file:OptIn(org.jetbrains.kotlin.compiler.plugin.ExperimentalCompilerApi::class)

package dotktx.atomicfu.compiler

import org.jetbrains.kotlin.backend.common.extensions.IrGenerationExtension
import org.jetbrains.kotlin.compiler.plugin.*
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.config.CompilerConfigurationKey
import org.jetbrains.kotlin.fir.extensions.FirExtensionRegistrar
import org.jetbrains.kotlinx.atomicfu.compiler.diagnostic.AtomicfuErrors
import org.jetbrains.kotlinx.atomicfu.compiler.diagnostic.AtomicfuFirCheckers

private const val PLUGIN_ID = "dotktx.atomicfu"
private val diagnostics = CompilerConfigurationKey<Boolean>("AtomicFU FIR diagnostics")

class AtomicFuOptions : CommandLineProcessor {
    override val pluginId = PLUGIN_ID
    override val pluginOptions = listOf(
        CliOption("diagnostics", "true|false", "Run the upstream AtomicFU FIR checkers", required = false)
    )

    override fun processOption(option: AbstractCliOption, value: String, configuration: CompilerConfiguration) {
        configuration.put(diagnostics, value.toBooleanStrictOrNull()
            ?: throw CliOptionProcessingException("Expected true or false for AtomicFU diagnostics"))
    }
}

class AtomicFuRegistrar : CompilerPluginRegistrar() {
    override val pluginId = PLUGIN_ID
    override val supportsK2 = true

    override fun ExtensionStorage.registerExtensions(configuration: CompilerConfiguration) {
        if (configuration[diagnostics] != false) {
            FirExtensionRegistrar.registerExtension(object : FirExtensionRegistrar() {
                override fun ExtensionRegistrarContext.configurePlugin() {
                    +::AtomicfuFirCheckers
                    registerDiagnosticContainers(AtomicfuErrors)
                }
            })
        }
        IrGenerationExtension.registerExtension(AtomicFuLowering)
    }
}
