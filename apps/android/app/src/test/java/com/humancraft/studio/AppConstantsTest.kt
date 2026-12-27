package com.humancraft.studio

import org.junit.Assert.assertEquals
import org.junit.Test

class AppConstantsTest {
    @Test
    fun displayNameIsStable() {
        assertEquals("HumanCraft Studio", AppConstants.displayName)
    }
}
