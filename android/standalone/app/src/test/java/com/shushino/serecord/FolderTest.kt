package com.shushino.serecord

import org.junit.Test
import org.junit.Assert.assertEquals

class FolderTest {
    @Test fun phoneSubfolder() {
        assertEquals("Phone / Classes/Year 3",folderLabel("primary:Classes/Year 3"))
    }
    @Test fun sdCardSubfolder() {
        assertEquals("Storage 8A71-2201 / Lectures",folderLabel("8A71-2201:Lectures"))
    }
}
