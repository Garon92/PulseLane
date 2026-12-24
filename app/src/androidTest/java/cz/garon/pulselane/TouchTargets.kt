package cz.garon.pulselane

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * Task 8.7: every control shown under [root] (anything clickable or long-clickable) that is smaller than 48 dp in either
 * direction, described for an assertion message; empty when all are large enough.
 */
internal fun smallTargets(root: View): List<String> {
    val minimum = 48 * root.resources.displayMetrics.density - .5f
    val found = mutableListOf<String>()
    fun walk(view: View) {
        if (!view.isShown) return
        if ((view.isClickable || view.isLongClickable) && (view.width < minimum || view.height < minimum)) {
            val label = (view as? TextView)?.text?.toString()?.takeIf { it.isNotBlank() } ?: view.contentDescription ?: ""
            val d = root.resources.displayMetrics.density
            found += "${view.javaClass.simpleName} \"$label\" ${(view.width / d).toInt()}×${(view.height / d).toInt()} dp"
        }
        if (view is ViewGroup) for (k in 0 until view.childCount) walk(view.getChildAt(k))
    }
    walk(root)
    return found
}

/** Task 8.7: every shown view under [root] that reaches outside it, so part of it would be cut off. */
internal fun cutOff(root: ViewGroup): List<String> {
    val found = mutableListOf<String>()
    val box = Rect()
    fun walk(view: View) {
        if (!view.isShown || view.width == 0 || view.height == 0) return
        if (view !== root) {
            box.set(0, 0, view.width, view.height)
            root.offsetDescendantRectToMyCoords(view, box)
            if (box.left < -1 || box.top < -1 || box.right > root.width + 1 || box.bottom > root.height + 1) {
                val label = (view as? TextView)?.text?.toString() ?: view.javaClass.simpleName
                found += "\"$label\" at $box in ${root.width}×${root.height}"
            }
        }
        if (view is ViewGroup) for (k in 0 until view.childCount) walk(view.getChildAt(k))
    }
    walk(root)
    return found
}
