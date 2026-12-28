package com.silentexec.android;

/** Same actual search screen, with an independent test-only field replacement control. */
public final class StrictGenericSearchReplacementActivity extends StrictGenericSearchSyntheticActivity {
    @Override protected boolean allowsFieldReplacement() { return true; }
}
