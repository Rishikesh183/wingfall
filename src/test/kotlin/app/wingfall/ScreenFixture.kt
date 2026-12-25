package app.wingfall

/** A pretend screen where each button sits on its own row. */
internal fun button(label: String, id: String? = null, checked: Boolean? = null, row: Int = 0) = ControlTarget(
    label, ControlNode("0.$row", 1, "android.widget.Button", id?.let { "shop:id/$it" }, null),
    left = 0, top = row * 100, right = 500, bottom = row * 100 + 90, clickable = true, checked = checked
)

internal fun screenOf(vararg targets: ControlTarget) = ControlScreen("shop", 7, targets.toList())
