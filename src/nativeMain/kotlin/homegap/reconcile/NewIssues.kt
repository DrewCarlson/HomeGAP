package homegap.reconcile

import homegap.model.LabelIssue

/**
 * Gives each issue of the labels to the log one time. A pass finds the same issue again until
 * the user repairs the label, so the log would hold nothing else. An issue that goes away and
 * comes back is new.
 */
internal class NewIssues {
    private var open = emptySet<LabelIssue>()

    /** The issues of [current] that the last call did not have. */
    fun of(current: List<LabelIssue>): List<LabelIssue> {
        val fresh = current.filter { it !in open }.distinct()
        open = current.toSet()
        return fresh
    }
}
