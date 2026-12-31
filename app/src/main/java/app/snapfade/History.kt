package app.snapfade

class History<T>(initial: T) {
    var current = initial
        private set
    private val past = ArrayDeque<T>()
    private val future = ArrayDeque<T>()

    val canUndo get() = past.isNotEmpty()
    val canRedo get() = future.isNotEmpty()

    fun push(next: T) {
        past.addLast(current)
        future.clear()
        current = next
    }

    /** Swaps the current state without a new undo step. */
    fun amend(next: T) {
        future.clear()
        current = next
    }

    fun undo() {
        future.addLast(current)
        current = past.removeLast()
    }

    fun redo() {
        past.addLast(current)
        current = future.removeLast()
    }
}
