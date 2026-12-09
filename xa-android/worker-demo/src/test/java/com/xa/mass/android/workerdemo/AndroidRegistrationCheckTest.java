package com.xa.mass.android.workerdemo;

import static org.junit.Assert.*;

import android.app.Application;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(application = Application.class, sdk = 33)
public class AndroidRegistrationCheckTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void returnsAndRetainsTheActualWorkersReceiptsAcrossRestart() throws Exception {
        File directory = temporary.newFolder();
        String pkg = "com.xa.mass.integration.androidworker.lab2";
        AndroidRegistrationCheck first = new AndroidRegistrationCheck(directory, pkg, "supply", "b", () -> "device-2");
        assertEquals("restricted", first.profile);
        first.prepared("device-2");
        String ready = new String(Files.readAllBytes(directory.toPath().resolve("provider-ready.json")), StandardCharsets.UTF_8);
        assertTrue(ready.contains("\"workerId\":\"device-2\""));
        assertTrue(ready.contains("\"providerUserId\":\"b\""));
        String yes = first.check(Map.of("number", "+8617000000002"));
        assertTrue(yes.contains("\"registered\":true"));
        AndroidRegistrationCheck next = new AndroidRegistrationCheck(directory, pkg, "supply", "b", () -> "device-2");
        assertFalse(directory.toPath().resolve("provider-ready.json").toFile().exists());
        String no = next.check(Map.of("number", "+8617000000003"));
        assertTrue(no.contains("\"registered\":false"));
        assertThrows(IllegalArgumentException.class, () -> next.check(Map.of("number", "invalid")));
        assertEquals(List.of(yes, no), Files.readAllLines(directory.toPath().resolve("provider-receipts.jsonl")));
    }
}
