package com.github.cchgui.ui.toolwindow;

import com.github.cchgui.settings.TabStateService;

final class TabSessionRestorePolicy {

    private TabSessionRestorePolicy() {
    }

    static boolean shouldLoadHistory(TabStateService.TabSessionState savedState) {
        return savedState != null && isNonEmpty(savedState.sessionId);
    }

    static boolean shouldLoadImmediately(TabStateService.TabSessionState savedState, boolean selectedTab) {
        return selectedTab && shouldLoadHistory(savedState);
    }

    private static boolean isNonEmpty(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
