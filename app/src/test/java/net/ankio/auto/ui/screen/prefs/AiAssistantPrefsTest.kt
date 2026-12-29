/*
 * Copyright (C) 2026 ankio(ankio@ankio.net)
 * Licensed under the Apache License, Version 3.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *         http://www.apache.org/licenses/LICENSE-3.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package net.ankio.auto.ui.screen.prefs

import net.ankio.auto.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiAssistantPrefsTest {
    private val prompts = mutableListOf<PromptEntry>()
    private val store = MapPrefStore()
    private var opened = 0
    private var chats = 0
    private val c = AiAssistantPrefs.controller(store, { opened++ }, openChat = { chats++ }, openPrompt = { prompts.add(it) })

    @Test fun featuresDisabledUntilAvailable() {
        val bill = c.find("aiBillRecognition") as SwitchPref
        assertFalse(bill.enabled())
        c.toggle(bill, true)
        assertFalse(store.bool("aiBillRecognition"))
        c.toggle(c.find("featureAiAvailable") as SwitchPref, true)
        c.toggle(bill, true)
        assertTrue(store.bool("aiBillRecognition"))
    }

    @Test fun visionFollowsBothSwitchesWithoutForgettingThePreference() {
        val vision = c.find("aiVisionRecognition") as SwitchPref
        val ai = c.find("featureAiAvailable") as SwitchPref
        val bill = c.find("aiBillRecognition") as SwitchPref
        c.toggle(ai, true)
        assertFalse(vision.enabled())
        c.toggle(bill, true)
        assertTrue(vision.enabled())
        c.toggle(vision, true)
        c.toggle(bill, false)
        assertFalse(vision.enabled())
        c.toggle(vision, false)
        assertTrue(vision.get())
        c.toggle(bill, true)
        c.toggle(ai, false)
        assertFalse(vision.enabled())
    }

    @Test fun configAlwaysClickable() {
        val links = c.sections.flatMap { it.items }.filterIsInstance<ClickPref>()
        assertEquals(listOf("aiConfig", "agentOpen") + PromptEntry.entries.map { it.key }, links.map { it.key })
        c.click(c.find("aiConfig"))
        c.click(c.find("agentOpen"))
        assertEquals(1, opened)
        assertEquals(1, chats)
    }

    @Test fun presetSitsBelowConfigAndDisabledRulePolicyStaysIndependent() {
        assertEquals(listOf("aiConfig", "aiPreset", "agentOpen"), c.sections.first().items.map { it.key })
        val toggles = c.sections[1].items.map { it.key }
        assertEquals("ruleMatchIncludeDisabled", toggles[toggles.indexOf("aiBillRecognition") + 1])
        c.click(c.find("ruleMatchIncludeDisabled"))
        assertTrue(store.bool("ruleMatchIncludeDisabled"))
        assertFalse(store.bool("featureAiAvailable"))
    }

    @Test fun managementIsAvailableEvenWhenRecognitionIsOff() {
        assertFalse(store.bool("featureAiAvailable"))
        assertEquals(listOf(PromptEntry.BILL, PromptEntry.ASSET, PromptEntry.CATEGORY, PromptEntry.SUMMARY,
            PromptEntry.AGENT), PromptEntry.entries)
        assertEquals("aiAgentExtraPrompt", PromptEntry.AGENT.key)
        assertEquals("ai_agent_extra_prompt", PromptEntry.AGENT.type.key)
        assertEquals(PromptEntry.AGENT, PromptEntry.entries.single { it.type.appendOnly })
        PromptEntry.entries.forEach { c.click(c.find(it.key)) }
        assertEquals(PromptEntry.entries, prompts)
        assertNull(c.editing)
    }

    @Test fun promptStatusRecognizesStoredDefaultsAndCustomText() {
        for (entry in PromptEntry.entries) {
            assertEquals(R.string.prompt_default, entry.status(""))
            assertEquals(R.string.prompt_default, entry.status("   "))
            assertEquals(R.string.prompt_default, entry.status(entry.type.defaultText))
            assertEquals(R.string.prompt_custom, entry.status(entry.type.defaultText + "要求"))
        }
    }
}
