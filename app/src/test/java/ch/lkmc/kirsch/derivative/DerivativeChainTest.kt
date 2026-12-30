package ch.lkmc.kirsch.derivative

import org.junit.Assert.assertEquals
import org.junit.Test

class DerivativeChainTest {
    @Test
    fun followsParentLinksFromOldestRestorationToActiveOutput() {
        val nodes = listOf(
            DerivativeNode("master.jpg", "acquisition-master", "", null),
            DerivativeNode("descreen.jpg", "restored", "descreen", "master.jpg"),
            DerivativeNode("rotated.jpg", "restored", "rotate-clockwise", "descreen.jpg"),
        )
        assertEquals(
            listOf("descreen", "rotate-clockwise"),
            DerivativeChain.restorationRecipes(nodes, "rotated.jpg"),
        )
    }

    @Test
    fun stopsAtAnUnrestoredAncestorAndIgnoresUnrelatedRestorations() {
        val nodes = listOf(
            DerivativeNode("master.jpg", "acquisition-master", "", null),
            DerivativeNode("other.jpg", "restored", "fade", "master.jpg"),
            DerivativeNode("rotated.jpg", "acquisition-derived", "rotate-clockwise", "master.jpg"),
            DerivativeNode("dust.jpg", "restored", "dust-scratch", "rotated.jpg"),
        )
        assertEquals(listOf("dust-scratch"), DerivativeChain.restorationRecipes(nodes, "dust.jpg"))
        assertEquals(listOf("fade"), DerivativeChain.restorationRecipes(nodes, "other.jpg"))
        assertEquals(emptyList<String>(), DerivativeChain.restorationRecipes(nodes, "rotated.jpg"))
    }

    @Test
    fun toleratesMissingParentsBlankRecipesAndCycles() {
        val nodes = listOf(
            DerivativeNode("a.jpg", "restored", "", "missing.jpg"),
            DerivativeNode("b.jpg", "restored", "fade", "c.jpg"),
            DerivativeNode("c.jpg", "restored", "descreen", "b.jpg"),
        )
        assertEquals(emptyList<String>(), DerivativeChain.restorationRecipes(nodes, "a.jpg"))
        assertEquals(listOf("descreen", "fade"), DerivativeChain.restorationRecipes(nodes, "b.jpg"))
        assertEquals(emptyList<String>(), DerivativeChain.restorationRecipes(nodes, "unknown.jpg"))
    }
}
