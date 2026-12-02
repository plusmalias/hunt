package com.hunt.core.marauder

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarauderGuideTest {

    @Test fun everyThreatKindHasACuratedCard() {
        for (kind in MarauderGuide.threatKinds) {
            val c = MarauderGuide.forThreat(kind)
            assertTrue("threat '$kind' what", c.what.length > 20)
            assertTrue("threat '$kind' see", c.see.isNotBlank())
            assertTrue("threat '$kind' defend", c.defend.length > 20)
            assertFalse("threat '$kind' not the generic fallback", c.what.startsWith("No note yet"))
        }
    }

    @Test fun everyCommandResolvesToACard() {
        for (cmd in MarauderCommands.all) {
            val c = MarauderGuide.card(cmd.id)
            assertTrue("command '${cmd.id}' has a title", c.title.isNotBlank())
            assertTrue("command '${cmd.id}' has a 'what'", c.what.isNotBlank())
        }
    }

    @Test fun everyAttackCardTeachesADefence() {
        // The point of the learning layer: every offensive command carries blue-team / defence guidance.
        for (cmd in MarauderCommands.all.filter { it.tx }) {
            val c = MarauderGuide.card(cmd.id)
            assertTrue("TX command '${cmd.id}' has defence guidance", c.defend.length > 15)
        }
    }

    @Test fun unknownKeyGivesSafeFallback() {
        val c = MarauderGuide.card("nope-not-real")
        assertTrue(c.what.startsWith("No note yet"))
    }
}
