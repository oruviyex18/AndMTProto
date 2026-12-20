package io.github.oruviyex18.andmtproto.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SetupChecklistTest {
    private val nothingSet = SetupFacts(
        batteryExempt = false, miui = false, backgroundConfirmed = false,
        autostart = AutostartKind.NONE, miuiAutostart = null, autostartConfirmed = false,
        startOnBoot = false, bootSkipped = false, notifications = false, notificationsSkipped = false,
    )

    private fun List<SetupItem>.of(step: SetupStep) = single { it.step == step }

    @Test
    fun stockAndroidHasNoAutostartStep() {
        val items = setupItems(nothingSet)
        assertEquals(listOf(SetupStep.BACKGROUND, SetupStep.BOOT, SetupStep.NOTIFICATIONS), items.map { it.step })
        assertTrue(items.none { it.done })
    }

    @Test
    fun backgroundIsReadOutsideMiuiAndCanBeConfirmedOnlyOnMiui() {
        assertTrue(setupItems(nothingSet.copy(batteryExempt = true)).of(SetupStep.BACKGROUND).done)
        // A stale "Done" from MIUI doesn't count elsewhere, and there's no "Done" button.
        val stock = setupItems(nothingSet.copy(backgroundConfirmed = true)).of(SetupStep.BACKGROUND)
        assertFalse(stock.done)
        assertFalse(stock.confirm)
        val miui = setupItems(nothingSet.copy(miui = true, backgroundConfirmed = true)).of(SetupStep.BACKGROUND)
        assertTrue(miui.done)
        assertTrue(miui.confirm)
    }

    @Test
    fun miuiAutostartIsReadOrConfirmed() {
        val miui = nothingSet.copy(miui = true, autostart = AutostartKind.MIUI)
        assertFalse(setupItems(miui.copy(miuiAutostart = false)).of(SetupStep.AUTOSTART).done)
        assertTrue(setupItems(miui.copy(miuiAutostart = true)).of(SetupStep.AUTOSTART).done)
        assertTrue(setupItems(miui.copy(autostartConfirmed = true)).of(SetupStep.AUTOSTART).done)
    }

    @Test
    fun otherMakersAutostartNeedsTheUsersTick() {
        val oem = nothingSet.copy(autostart = AutostartKind.OEM)
        val open = setupItems(oem).of(SetupStep.AUTOSTART)
        assertFalse(open.done)
        assertTrue(open.confirm)
        assertTrue(setupItems(oem.copy(autostartConfirmed = true)).of(SetupStep.AUTOSTART).done)
    }

    @Test
    fun bootAndNotificationsAreDoneWhenSetOrSkipped() {
        val items = setupItems(nothingSet)
        assertTrue(items.of(SetupStep.BOOT).skip && items.of(SetupStep.NOTIFICATIONS).skip)
        assertTrue(setupItems(nothingSet.copy(startOnBoot = true)).of(SetupStep.BOOT).done)
        assertTrue(setupItems(nothingSet.copy(bootSkipped = true)).of(SetupStep.BOOT).done)
        assertTrue(setupItems(nothingSet.copy(notifications = true)).of(SetupStep.NOTIFICATIONS).done)
        assertTrue(setupItems(nothingSet.copy(notificationsSkipped = true)).of(SetupStep.NOTIFICATIONS).done)
    }

    @Test
    fun everythingSetLeavesNothingToDo() {
        val all = nothingSet.copy(batteryExempt = true, startOnBoot = true, notifications = true)
        assertTrue(setupItems(all).all { it.done })
    }

    @Test
    fun anUpdateKeepsOnlyStartOnBootOff() {
        assertEquals(setOf(SetupStep.BOOT), earlierChoices(updated = true, startOnBoot = false))
        assertEquals(emptySet<SetupStep>(), earlierChoices(updated = true, startOnBoot = true))
        // A fresh install gets every step.
        assertEquals(emptySet<SetupStep>(), earlierChoices(updated = false, startOnBoot = false))
    }

    @Test
    fun settingsOpenOnlyWhenAndroidShowedNoDialog() {
        // First ask, the user refuses: Android will ask once more, so nothing opens.
        assertFalse(settingsAfterRefusal(false, askedBefore = false, rationaleBefore = false, rationaleAfter = true))
        // First ask, the dialog closed without an answer.
        assertFalse(settingsAfterRefusal(false, askedBefore = false, rationaleBefore = false, rationaleAfter = false))
        // Second "Don't allow": the user just answered.
        assertFalse(settingsAfterRefusal(false, askedBefore = true, rationaleBefore = true, rationaleAfter = false))
        // Denied for good: no dialog came up, so the settings page is the only way.
        assertTrue(settingsAfterRefusal(false, askedBefore = true, rationaleBefore = false, rationaleAfter = false))
        // Allowed: nothing to open.
        assertFalse(settingsAfterRefusal(true, askedBefore = true, rationaleBefore = false, rationaleAfter = false))
    }
}
