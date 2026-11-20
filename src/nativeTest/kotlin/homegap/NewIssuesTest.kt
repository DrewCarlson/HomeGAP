package homegap

import homegap.model.LabelIssue
import homegap.reconcile.NewIssues
import kotlin.test.Test
import kotlin.test.assertEquals

class NewIssuesTest {
    @Test
    fun anIssueThatStaysGoesToTheLogOneTime() {
        val issues = NewIssues()
        val router = LabelIssue("traefik", "router app@docker uses internal-allowlist")
        val label = LabelIssue("app", "unknown label 'homegap.service.port' ignored")
        assertEquals(listOf(router), issues.of(listOf(router, router)))
        assertEquals(emptyList(), issues.of(listOf(router)))
        assertEquals(listOf(label), issues.of(listOf(router, label)))
        // An issue that the user repaired and that comes back is new.
        assertEquals(emptyList(), issues.of(listOf(label)))
        assertEquals(listOf(router), issues.of(listOf(router, label)))
    }
}
