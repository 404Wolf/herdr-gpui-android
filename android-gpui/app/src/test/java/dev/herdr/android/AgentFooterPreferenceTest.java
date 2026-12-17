package dev.herdr.android;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import dev.herdr.android.testing.InMemoryPrefs;
import org.junit.Test;

public class AgentFooterPreferenceTest {
    @Test
    public void footerIsHiddenByDefaultAndBothChoicesSurviveReload() {
        InMemoryPrefs preferences = new InMemoryPrefs();
        assertFalse(AgentFooterPreference.show(preferences));
        AgentFooterPreference.save(preferences.edit(), true).apply();
        assertTrue(AgentFooterPreference.show(preferences.reopened()));
        AgentFooterPreference.save(preferences.edit(), false).apply();
        assertFalse(AgentFooterPreference.show(preferences.reopened()));
    }
}
