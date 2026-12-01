package com.tv.smartassist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SmartTubeControlTest {
    @Test
    fun sectionsMatchArabicLabelsWithShadda() {
        assertEquals("history", SmartTubeControl.sectionKey("السجلّ"))
        assertEquals("subscriptions", SmartTubeControl.sectionKey("subscriptions"))
        assertEquals("subscriptions", SmartTubeControl.sectionKey("الاشتراكات"))
        assertEquals("my_videos", SmartTubeControl.sectionKey("my videos"))
        assertNull(SmartTubeControl.sectionKey("nonsense"))
    }

    @Test
    fun handlesAreCleaned() {
        assertEquals("@aljazeera", SmartTubeControl.cleanHandle("@aljazeera"))
        assertEquals("@AlArabiya", SmartTubeControl.cleanHandle("AlArabiya"))
        assertEquals("@mbc", SmartTubeControl.cleanHandle("https://www.youtube.com/@mbc"))
        assertNull(SmartTubeControl.cleanHandle(""))
        assertNull(SmartTubeControl.cleanHandle("قناة الجزيرة"))
    }

    @Test
    fun seekPressesRoundToTenSecondSteps() {
        assertEquals(60, SmartTubeControl.presses(600))
        assertEquals(3, SmartTubeControl.presses(-30))
        assertEquals(1, SmartTubeControl.presses(4))
        assertEquals(120, SmartTubeControl.presses(36_000))
    }
}
