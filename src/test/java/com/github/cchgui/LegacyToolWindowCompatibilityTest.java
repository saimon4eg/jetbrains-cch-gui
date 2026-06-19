package com.github.cchgui;

import org.junit.Test;

import static org.junit.Assert.assertTrue;

public class LegacyToolWindowCompatibilityTest {

    @Test
    public void legacyToolWindowClassRemainsAssignableToCurrentImplementation() {
        assertTrue(
            com.github.cchgui.ui.toolwindow.ClaudeSDKToolWindow.class
                .isAssignableFrom(ClaudeSDKToolWindow.class)
        );
    }
}
