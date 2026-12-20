package com.briqt.moke.kernel

import com.briqt.moke.MokeApplication
import java.io.Serializable
import java.lang.reflect.Method
import org.robolectric.annotation.Config
import org.robolectric.config.ConfigurationRegistry
import org.robolectric.pluginapi.TestEnvironmentLifecyclePlugin
import org.robolectric.pluginapi.config.Configurer

// The native singleton and system properties span test class loaders.
internal const val KERNEL_FAILURE = "com.briqt.moke.test.kernelFailure"

internal fun kernelUnavailable(): Boolean = System.getProperty(KERNEL_FAILURE) != null

internal fun checkSharedKernel() {
    System.getProperty(KERNEL_FAILURE)?.let { error(it) }
}

internal fun markKernelUnavailable(failure: Throwable) {
    val origin = runCatching { ConfigurationRegistry.get(TestMethod::class.java).name }
        .getOrElse { "unknown test ($it)" }
    val reason = "Shared kernel unavailable after teardown failed in $origin: $failure"
    System.getProperties().putIfAbsent(KERNEL_FAILURE, reason)
}

// Application startup can open the store before any test rule or setup method runs.
internal class KernelApplicationGuard : TestEnvironmentLifecyclePlugin {
    override fun onSetupApplicationState() {
        val application = ConfigurationRegistry.get(Config::class.java).application.java
        if (application.name == MokeApplication::class.java.name || application == Config.DEFAULT_APPLICATION) {
            checkSharedKernel()
        }
    }
}

// Keep the method available through teardown, including calls from @After.
internal class TestMethod(val name: String) : Serializable

internal class TestMethodConfigurer : Configurer<TestMethod> {
    override fun getConfigClass() = TestMethod::class.java
    override fun defaultConfig() = TestMethod("unknown test")
    override fun getConfigFor(packageName: String): TestMethod? = null
    override fun getConfigFor(testClass: Class<*>): TestMethod? = null
    override fun getConfigFor(method: Method) = TestMethod("${method.declaringClass.name}#${method.name}")
    override fun merge(parent: TestMethod, child: TestMethod) = child
}
