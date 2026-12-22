package com.laiba.assistant;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Read-only scanner for date-named JSONL files.
 * The directory is configurable for future reuse.
 */
public final class MemoryScanner {
    private static final String DATE_PATTERN = "yyyy-MM-dd";
    private static final String FILE_PATTERN =
        "\\d{4}-\\d{2}-\\d{2}\\.jsonl";

    private final File directory;
    private final int lookbackDays;

    public MemoryScanner(
            File appFilesDirectory,
            String relativeDirectory,
            int lookbackDays) throws Exception {

        if (appFilesDirectory == null ||
                relativeDirectory == null ||
                relativeDirectory.trim().isEmpty() ||
                lookbackDays < 1) {
            throw new IllegalArgumentException(
                "Invalid memory scanner configuration");
        }

        File root = appFilesDirectory.getCanonicalFile();
        File target = new File(
            root, relativeDirectory).getCanonicalFile();

        String rootPath = root.getPath() + File.separator;

        if (!target.getPath().startsWith(rootPath)) {
            throw new SecurityException(
                "Memory directory must remain inside app files");
        }

        this.directory = target;
        this.lookbackDays = lookbackDays;
    }

    public List<File> scan() throws Exception {
        if (!directory.exists()) {
            return Collections.emptyList();
        }

        if (!directory.isDirectory()) {
            throw new IllegalStateException(
                "Memory path is not a directory");
        }

        Calendar cutoff = Calendar.getInstance();
        cutoff.set(Calendar.HOUR_OF_DAY, 0);
        cutoff.set(Calendar.MINUTE, 0);
        cutoff.set(Calendar.SECOND, 0);
        cutoff.set(Calendar.MILLISECOND, 0);
        cutoff.add(
            Calendar.DAY_OF_YEAR,
            -(lookbackDays - 1));

        Date oldestAllowed = cutoff.getTime();

        SimpleDateFormat formatter =
            new SimpleDateFormat(DATE_PATTERN, Locale.US);
        formatter.setLenient(false);

        File[] entries = directory.listFiles();
        if (entries == null) {
            throw new IllegalStateException(
                "Unable to list memory directory");
        }

        List<File> result = new ArrayList<>();

        for (File file : entries) {
            String name = file.getName();

            if (!name.matches(FILE_PATTERN) ||
                    !file.isFile()) {
                continue;
            }

            // Do not follow files outside the configured directory.
            File canonical = file.getCanonicalFile();

            if (!directory.equals(canonical.getParentFile())) {
                continue;
            }

            String dateText = name.substring(0, 10);

            try {
                Date fileDate = formatter.parse(dateText);

                if (fileDate != null &&
                        !fileDate.before(oldestAllowed) &&
                        !fileDate.after(new Date())) {
                    result.add(canonical);
                }
            } catch (Exception ignored) {
                // Ignore invalid calendar dates.
            }
        }

        Collections.sort(result, new Comparator<File>() {
            @Override
            public int compare(File left, File right) {
                return left.getName().compareTo(right.getName());
            }
        });

        return Collections.unmodifiableList(result);
    }
}
