package ch.lkmc.kirsch.derivative

internal data class DerivativeNode(
    val path: String,
    val kind: String,
    val recipe: String,
    val parentPath: String?,
)

/** Walks the derivative graph without assuming source order. */
internal object DerivativeChain {
    /**
     * Returns the restoration recipe IDs from the oldest ancestor to the active
     * output, or an empty list when the active output descends from an
     * acquisition-derived image rather than a restoration.
     */
    fun restorationRecipes(nodes: List<DerivativeNode>, previewPath: String): List<String> {
        val byPath = mutableMapOf<String, DerivativeNode>()
        nodes.forEach { byPath[it.path] = it }
        val recipes = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        var path: String? = previewPath
        while (path != null && visited.add(path)) {
            val node = byPath[path] ?: break
            if (node.kind != "restored") break
            if (node.recipe.isNotBlank()) recipes.addFirst(node.recipe)
            path = node.parentPath?.takeIf(String::isNotBlank)
        }
        return recipes.toList()
    }
}
