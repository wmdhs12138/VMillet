package io.github.wmdhs12138.millet.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RomCapabilitiesSignatureTest {

    @Suppress("unused")
    private class SignatureTarget {
        fun oldSignature(value: String) = value
        fun newSignature(value: String, flag: Boolean) = value
    }

    private fun spec(
        methodName: String,
        paramTypes: List<Any>
    ) = HookSpec(
        id = "T1",
        name = "SignatureTarget#$methodName",
        targetClass = SignatureTarget::class.java.name,
        methodName = methodName,
        paramTypes = paramTypes,
    )

    @Test
    fun installableRequiresExactSignatureNotJustMethodName() {
        val loader = SignatureTarget::class.java.classLoader
        assertTrue(
            RomCapabilities.isInstallable(
                spec("oldSignature", listOf(String::class.java)),
                loader
            )
        )
        assertTrue(
            RomCapabilities.isInstallable(
                spec("newSignature", listOf(String::class.java, Boolean::class.javaPrimitiveType!!)),
                loader
            )
        )
        assertFalse(
            RomCapabilities.isInstallable(
                spec("oldSignature", listOf(String::class.java, Boolean::class.javaPrimitiveType!!)),
                loader
            )
        )
    }

    @Test
    fun installableHonorsRuntimeParamResolver() {
        val loader = SignatureTarget::class.java.classLoader
        val resolved = HookSpec(
            id = "T2",
            name = "SignatureTarget#newSignature",
            targetClass = SignatureTarget::class.java.name,
            methodName = "newSignature",
            paramTypes = listOf(String::class.java),
            paramResolver = { _, clazz ->
                clazz.declaredMethods.firstOrNull { it.name == "newSignature" }
                    ?.parameterTypes?.toList()
            },
        )
        assertTrue(RomCapabilities.isInstallable(resolved, loader))
    }
}
