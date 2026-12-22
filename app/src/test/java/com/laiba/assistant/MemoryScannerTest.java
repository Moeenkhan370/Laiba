package com.laiba.assistant;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.*;

public class MemoryScannerTest {
    @Test
    public void missingDirectoryReturnsEmptyList() throws Exception {
        File root = Files.createTempDirectory("laiba-memory-missing").toFile();
        MemoryScanner scanner = new MemoryScanner(root, "memory/daily", 30);
        assertTrue(scanner.scan().isEmpty());
    }

    @Test
    public void scanIncludesOnlyValidDateNamedJsonlFiles() throws Exception {
        File root = Files.createTempDirectory("laiba-memory-scan").toFile();
        File daily = new File(root, "memory/daily");
        assertTrue(daily.mkdirs());

        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        File valid = new File(daily, today + ".jsonl");
        File invalidName = new File(daily, "notes.txt");
        assertTrue(valid.createNewFile());
        assertTrue(invalidName.createNewFile());

        MemoryScanner scanner = new MemoryScanner(root, "memory/daily", 30);
        List<File> result = scanner.scan();

        assertEquals(1, result.size());
        assertEquals(valid.getCanonicalFile(), result.get(0));
    }

    @Test
    public void rejectsDirectoryTraversal() throws Exception {
        File root = Files.createTempDirectory("laiba-memory-path").toFile();
        try {
            new MemoryScanner(root, "../outside", 30);
            fail("Expected traversal path to be rejected");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("inside app files"));
        }
    }

    @Test
    public void rejectsInvalidConfiguration() throws Exception {
        File root = Files.createTempDirectory("laiba-memory-config").toFile();
        try {
            new MemoryScanner(root, "memory/daily", 0);
            fail("Expected zero lookback to be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("Invalid memory scanner"));
        }
    }
}
