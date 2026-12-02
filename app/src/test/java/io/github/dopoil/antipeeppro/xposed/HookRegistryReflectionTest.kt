package io.github.dopoil.antipeeppro.xposed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HookRegistryReflectionTest {

    private open class BaseTarget {
        @Suppress("unused")
        private val baseMarker: String = "base"

        @Suppress("unused")
        open fun canShowHideHeadsUp(flag: Boolean): Boolean = flag

        @Suppress("unused")
        fun canShowHideHeadsUp(a: String, b: Int): Boolean = a.isNotEmpty() && b > 0
    }

    private class ChildTarget : BaseTarget() {
        @Suppress("unused")
        private val customHolder: Int = 42

        override fun canShowHideHeadsUp(flag: Boolean): Boolean = !flag

        @Suppress("unused")
        fun canShowHideHeadsUp(a: String, b: Int, c: Boolean): Boolean = c && b > 0 && a.isNotEmpty()

        @Suppress("unused")
        private fun helperHideHeadsUpCheck(x: Int): Boolean = x == 1

        @Suppress("unused")
        fun helperHideHeadsUpVoid(x: Int) = Unit
    }

    @Test
    fun findAllMethodsByName_collectsAllOverloadsAndDeduplicatesSubclassOverrides() {
        val methods = HookRegistry.findAllMethodsByName(ChildTarget::class.java, "canShowHideHeadsUp")
        assertEquals(3, methods.size)

        val arities = methods.map { it.parameterCount }.sorted()
        assertEquals(listOf(1, 2, 3), arities)

        val oneArg = methods.first { it.parameterCount == 1 }
        assertEquals(ChildTarget::class.java, oneArg.declaringClass)
    }

    @Test
    fun findMethodsMatching_filtersByReturnTypeAndName() {
        val matches = HookRegistry.findMethodsMatching(ChildTarget::class.java) { m ->
            m.returnType == Boolean::class.javaPrimitiveType && m.name.contains("HideHeadsUp")
        }
        val names = matches.map { "${it.name}/${it.parameterCount}" }.toSet()
        assertTrue("helperHideHeadsUpCheck/1" in names)
        assertFalse("helperHideHeadsUpVoid/1" in names)
        assertTrue("canShowHideHeadsUp/1" in names)
        assertTrue("canShowHideHeadsUp/2" in names)
        assertTrue("canShowHideHeadsUp/3" in names)
    }

    @Test
    fun findFieldByPredicate_andGetFieldValueByPredicate_walkHierarchy() {
        val target = ChildTarget()
        val baseField = HookRegistry.findFieldByPredicate(target.javaClass) { it.type == String::class.java }
        assertNotNull(baseField)
        assertEquals("base", HookRegistry.getFieldValueByPredicate(target) { it.type == String::class.java })
        assertEquals(42, HookRegistry.getFieldValueByPredicate(target) { it.type == Int::class.javaPrimitiveType })
        assertNull(HookRegistry.getFieldValueByPredicate(target) { it.type == Double::class.javaPrimitiveType })
    }

    @Test
    fun describeDeclaredMethods_formatsAndCapsCleanly() {
        val summary = HookRegistry.describeDeclaredMethods(ChildTarget::class.java, maxCount = 2)
        assertTrue(summary.contains("->boolean") || summary.contains("->void"))
        assertTrue(summary.contains("(+"))

        assertEquals("<null>", HookRegistry.describeDeclaredMethods(null))
    }
}
