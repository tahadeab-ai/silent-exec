package com.silentexec.android;

/** The same real Search button only changes a counter, never opens an input. */
public final class StrictGenericSearchNoNavigationActivity extends StrictGenericSearchSyntheticActivity {
    @Override protected boolean opensSearchInput() { return false; }
}
