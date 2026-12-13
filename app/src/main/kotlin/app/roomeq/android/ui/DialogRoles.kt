package app.roomeq.android.ui

/**
 * What a dialog button means. One rule for the whole app: the filled button marks the default or expected next step;
 * a repeat, a "do it anyway" or a destructive action is never the filled default.
 * [order] is the left-to-right placement: dismiss on the left, the expected answer on the right.
 */
enum class DialogRole(val order: Int) {
    /** Dismiss, keep, discard, stop watching. Quiet. */
    CANCEL(0),
    /** Another way forward: Run again, Try again, "Keep anyway", an extra action. Quiet. */
    ALTERNATIVE(1),
    /** Throws data away or stops work that cannot be resumed: red text and outline, never filled. */
    DESTRUCTIVE(2),
    /** The default or expected next step. The only filled button; at most one per dialog. */
    EXPECTED(3),
}

/** One button of [Ui.roleDialog]. After the dialog is shown, the platform button carries its [role] as its `tag`. */
class DialogButton(val label: String, val role: DialogRole, val onClick: () -> Unit = {}) {
    companion object {
        /** The rules every dialog obeys; a violation is a programming error and fails at once (and in the gallery test). */
        fun check(buttons: List<DialogButton>) {
            require(buttons.isNotEmpty() && buttons.size <= 3) { "a dialog has 1 to 3 buttons, got ${buttons.size}" }
            require(buttons.count { it.role == DialogRole.EXPECTED } <= 1) { "a dialog has at most one expected (filled) button" }
            require(!(buttons.any { it.role == DialogRole.EXPECTED } && buttons.any { it.role == DialogRole.DESTRUCTIVE })) { "a destructive dialog has no filled button" }
            require(buttons.count { it.role == DialogRole.DESTRUCTIVE } <= 1) { "a dialog has at most one destructive button" }
        }
    }
}
