package com.fallahibagaskara.museswitcher

import org.junit.Assert.*
import org.junit.Test

class RedesignTest {
    private fun balance(remaining: Double, capacity: Double, unit: String = "tokens") =
        QuotaTotals.Balance(remaining, capacity, unit)

    @Test fun weightedQuota() {
        assertEquals(74, QuotaTotals.remainingPercent(balance(850.0, 1000.0), balance(620.0, 1000.0)))
        // 100% of 10 + 0% of 90 is 10%, not the mean of percentages.
        assertEquals(10, QuotaTotals.remainingPercent(balance(10.0, 10.0), balance(0.0, 90.0)))
        assertEquals(0, QuotaTotals.remainingPercent(balance(0.0, 100.0), balance(0.0, 100.0)))
    }

    @Test fun unknownQuotaIsNotZero() {
        assertNull(QuotaTotals.remainingPercent(null, balance(1.0, 2.0)))
        assertNull(QuotaTotals.remainingPercent(balance(1.0, 2.0, "requests"), balance(1.0, 2.0)))
        assertNull(QuotaTotals.remainingPercent(balance(3.0, 2.0), balance(1.0, 2.0)))
        assertNull(QuotaTotals.remainingPercent(balance(-1.0, 2.0), balance(1.0, 2.0)))
        assertNull(QuotaTotals.remainingPercent(balance(Double.NaN, 2.0), balance(1.0, 2.0)))
        assertNull(QuotaTotals.remainingPercent(balance(0.0, 0.0), balance(0.0, 0.0)))
    }

    @Test fun scopesAndDisabledSkills() {
        val s = LocalSkill(name = "Read", slug = "read", content = "Read.", enabled = true)
        assertTrue(s.eligible(accountId = "a"))
        assertFalse(s.copy(enabled = false).eligible(accountId = "a"))
        val account = s.copy(scope = LocalSkillScope.ACCOUNT, targetId = "a")
        assertTrue(account.eligible(accountId = "a"))
        assertFalse(account.eligible(accountId = "b"))
        assertFalse(account.eligible(groupId = "a"))
        val group = s.copy(scope = LocalSkillScope.GROUP_CHAT, targetId = "g")
        assertTrue(group.eligible(groupId = "g"))
        assertFalse(group.eligible(groupId = "other"))
        assertFalse(group.eligible(accountId = "g"))
        assertFalse(s.eligible())
    }

    @Test fun markdownReviewParser() {
        val parsed = SkillRegistry.parseMarkdown("---\nname: fact-check\ndescription: Check claims\n---\n\nReview facts.\n")
        assertEquals("fact-check", parsed.first)
        assertEquals("Check claims", parsed.second)
        assertEquals("Review facts.\n", parsed.third)
        assertEquals("Imported skill", SkillRegistry.parseMarkdown("# Plain markdown").first)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectMalformedMarkdown() {
        SkillRegistry.parseMarkdown("---\nname: unfinished\n")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectOversizedMarkdown() {
        SkillRegistry.parseMarkdown("x".repeat(SkillRegistry.MAX_IMPORT_BYTES + 1))
    }
}
