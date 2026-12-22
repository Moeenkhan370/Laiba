package com.laiba.assistant;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.core.app.ActivityScenario;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class MainActivitySmokeTest {
    @Test
    public void mainActivityLaunchesAndRemainsAlive() {
        try (ActivityScenario<MainActivity> scenario =
                ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                assertNotNull(activity.getWindow());
                assertNotNull(activity.getWindow().getDecorView());
                assertFalse(activity.isFinishing());
            });
        }
    }
}
