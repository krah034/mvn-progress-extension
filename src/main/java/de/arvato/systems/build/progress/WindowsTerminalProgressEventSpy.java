package de.arvato.systems.build.progress;

import java.time.Duration;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.maven.eventspy.EventSpy;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;

public final class WindowsTerminalProgressEventSpy implements EventSpy {

    private static final String ENABLED_PROPERTY = "wt.progress.enabled";
    private static final String INCLUDE_POM_PROJECTS_PROPERTY = "wt.progress.includePomProjects";
    private static final String CLEAR_ON_END_PROPERTY = "wt.progress.clearOnEnd";
    private static final String TITLE_ENABLED_PROPERTY = "wt.progress.title.enabled";
    private static final String TITLE_PREFIX_PROPERTY = "wt.progress.title.prefix";
    private static final String TITLE_RESET_VALUE_PROPERTY = "wt.progress.title.resetValue";
    private static final String DEBUG_ENABLED_PROPERTY = "wt.progress.debug.enabled";
    private static final String DEBUG_TITLE_PROPERTY = "wt.progress.debug.title";
    private static final String TRACE_ENABLED_PROPERTY = "wt.progress.trace.enabled";
    private static final AtomicBoolean ACTIVE_INSTANCE = new AtomicBoolean(false);
    private static final int STATE_HIDE = 0;
    private static final int STATE_DEFAULT = 1;
    private static final int STATE_ERROR = 2;
    private final Object lock = new Object();
    private final Set<String> completedProjects = new LinkedHashSet<>();

    private boolean enabled;
    private boolean includePomProjects;
    private boolean clearOnEnd;
    private boolean titleEnabled;
    private boolean debugEnabled;
    private boolean traceEnabled;
    private boolean instanceRegistered;
    private boolean buildFailed;
    private boolean sessionActive;
    private int totalProjects;
    private int lastState = -1;
    private int lastPercent = -1;
    private long sessionStartNanos;
    private long completedProjectDurationNanos;
    private long activeProjectStartNanos;
    private String activeProjectKey;
    private String activeProjectLabel;
    private String titlePrefix;
    private String titleResetValue;
    private String debugTitle;
    private String lastTitle;
    private OutputStream terminalOutput;
    private ScheduledExecutorService titleUpdater;

    @Override
    public void init(final Context context) {
        instanceRegistered = ACTIVE_INSTANCE.compareAndSet(false, true);
        enabled = instanceRegistered && isWindowsTerminalEnvironment();
        includePomProjects = false;
        clearOnEnd = true;
        titleEnabled = true;
        debugEnabled = false;
        traceEnabled = false;
        titlePrefix = "Maven build";
        titleResetValue = "";
        debugTitle = "WT progress debug";
        terminalOutput = new FileOutputStream(FileDescriptor.out);
    }

    @Override
    public void onEvent(final Object event) {
        if (!instanceRegistered) {
            return;
        }
        if (!(event instanceof ExecutionEvent executionEvent)) {
            return;
        }

        trace("event=" + executionEvent.getType());

        switch (executionEvent.getType()) {
            case SessionStarted -> onSessionStarted(executionEvent.getSession());
            case ProjectStarted -> {
                if (enabled && !debugEnabled) {
                    onProjectStarted(executionEvent.getProject());
                }
            }
            case ProjectSucceeded -> {
                if (enabled && !debugEnabled) {
                    onProjectCompleted(executionEvent.getProject(), false);
                }
            }
            case ProjectFailed -> {
                if (enabled && !debugEnabled) {
                    onProjectCompleted(executionEvent.getProject(), true);
                }
            }
            case SessionEnded -> {
                if (enabled) {
                    onSessionEnded();
                }
            }
            default -> {
                // Ignore all other Maven events.
            }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            stopTitleUpdater();
            resetTerminalState();
            resetState();
            if (instanceRegistered) {
                ACTIVE_INSTANCE.set(false);
                instanceRegistered = false;
            }
        }
    }

    private void onSessionStarted(final MavenSession session) {
        synchronized (lock) {
            if (sessionActive) {
                return;
            }
            stopTitleUpdater();
            resetState();
            reloadConfiguration(session);
            trace("sessionStarted enabled=" + enabled + " debug=" + debugEnabled + " trace=" + traceEnabled + " totalProjects=" + trackedProjects(session).size());
            if (!enabled) {
                return;
            }
            sessionActive = true;
            if (debugEnabled) {
                runDebugProbe();
                return;
            }
            totalProjects = trackedProjects(session).size();
            if (totalProjects > 0) {
                sessionStartNanos = System.nanoTime();
                emitProgress(STATE_DEFAULT, 0);
                emitTitle(buildTitle(sessionStartNanos));
                startTitleUpdater();
            }
        }
    }

    private void onProjectStarted(final MavenProject project) {
        if (project == null) {
            return;
        }

        synchronized (lock) {
            if (!isTrackedProject(project) || completedProjects.contains(projectKey(project))) {
                return;
            }

            activeProjectKey = projectKey(project);
            activeProjectLabel = project.getArtifactId();
            activeProjectStartNanos = System.nanoTime();
            emitTitle(buildTitle(activeProjectStartNanos));
        }
    }

    private void onProjectCompleted(final MavenProject project, final boolean failed) {
        if (project == null) {
            return;
        }

        synchronized (lock) {
            if (!isTrackedProject(project)) {
                return;
            }

            if (!completedProjects.add(projectKey(project))) {
                return;
            }

            recordCompletedProjectDuration(project);
            buildFailed = buildFailed || failed;
            emitProgress(buildFailed ? STATE_ERROR : STATE_DEFAULT, calculatePercent());
            emitTitle(buildTitle(System.nanoTime()));
        }
    }

    private void onSessionEnded() {
        synchronized (lock) {
            stopTitleUpdater();
            if (totalProjects > 0) {
                emitTitle(buildTitle(System.nanoTime()));
            }
            resetTerminalState();
            resetState();
        }
    }

    private int calculatePercent() {
        if (totalProjects <= 0) {
            return 0;
        }
        return Math.min(100, (int) Math.round((completedProjects.size() * 100.0d) / totalProjects));
    }

    private List<MavenProject> trackedProjects(final MavenSession session) {
        final List<MavenProject> allProjects = session.getProjects();
        final List<MavenProject> filtered = allProjects.stream()
            .filter(Objects::nonNull)
            .filter(this::isTrackedProject)
            .toList();
        return filtered.isEmpty() ? allProjects : filtered;
    }

    private boolean isTrackedProject(final MavenProject project) {
        return includePomProjects || !"pom".equals(project.getPackaging());
    }

    private void recordCompletedProjectDuration(final MavenProject project) {
        final long now = System.nanoTime();
        final String completedKey = projectKey(project);

        if (completedKey.equals(activeProjectKey) && activeProjectStartNanos > 0L) {
            completedProjectDurationNanos += Math.max(0L, now - activeProjectStartNanos);
            activeProjectKey = null;
            activeProjectLabel = null;
            activeProjectStartNanos = 0L;
            return;
        }

        final long averageDuration = averageProjectDurationNanos(now);
        if (averageDuration > 0L) {
            completedProjectDurationNanos += averageDuration;
        }
    }

    private void emitProgress(final int state, final int percent) {
        final int boundedPercent = Math.max(0, Math.min(100, percent));
        if (state == lastState && boundedPercent == lastPercent) {
            return;
        }

        emitSequence("9;4;" + state + ";" + boundedPercent);
        lastState = state;
        lastPercent = boundedPercent;
    }

    private void emitTitle(final String title) {
        if (!titleEnabled || Objects.equals(title, lastTitle)) {
            return;
        }

        emitSequence("0;" + title);
        lastTitle = title;
    }

    private void emitSequence(final String payload) {
        final byte[] bytes = ("\u001B]" + payload + "\u0007").getBytes(StandardCharsets.UTF_8);
        try {
            terminalOutput.write(bytes);
            terminalOutput.flush();
        } catch (final IOException ex) {
            throw new IllegalStateException("Failed to write terminal control sequence", ex);
        }
        if (debugEnabled) {
            System.err.println("[wt-progress] emitted sequence: " + payload);
        }
    }

    private String buildTitle(final long now) {
        final String percent = String.format(Locale.ROOT, "%.1f%%", calculateDisplayedPercent(now));
        final String eta = formatEta(now);
        final String project = activeProjectLabel == null ? "" : " | " + activeProjectLabel;
        return titlePrefix + " | " + percent + " | ETA " + eta + project;
    }

    private double calculateDisplayedPercent(final long now) {
        if (totalProjects <= 0) {
            return 0.0d;
        }

        double completedUnits = completedProjects.size();
        final double averageDuration = averageProjectDurationNanos(now);
        if (activeProjectStartNanos > 0L && averageDuration > 0.0d) {
            final double activeElapsed = Math.max(0L, now - activeProjectStartNanos);
            completedUnits += Math.min(0.99d, activeElapsed / averageDuration);
        }

        return Math.min(100.0d, (completedUnits * 100.0d) / totalProjects);
    }

    private String formatEta(final long now) {
        final long etaNanos = estimateRemainingNanos(now);
        if (etaNanos < 0L) {
            return "calculating...";
        }
        return formatDuration(Duration.ofNanos(etaNanos));
    }

    private long estimateRemainingNanos(final long now) {
        final int completedCount = completedProjects.size();
        if (totalProjects <= 0 || completedCount >= totalProjects) {
            return 0L;
        }

        final long averageDuration = averageProjectDurationNanos(now);
        if (averageDuration <= 0L) {
            return -1L;
        }
        if (completedCount == 0 && activeProjectStartNanos > 0L && averageDuration < TimeUnit.SECONDS.toNanos(1L)) {
            return -1L;
        }

        long remainingNanos = 0L;
        final int remainingProjects = totalProjects - completedCount;
        if (activeProjectStartNanos > 0L && remainingProjects > 0) {
            final long activeElapsed = Math.max(0L, now - activeProjectStartNanos);
            remainingNanos += Math.max(0L, averageDuration - activeElapsed);
            remainingNanos += (long) Math.max(0, remainingProjects - 1) * averageDuration;
            return remainingNanos;
        }

        remainingNanos += (long) remainingProjects * averageDuration;
        return remainingNanos;
    }

    private long averageProjectDurationNanos(final long now) {
        final int completedCount = completedProjects.size();
        if (completedCount > 0 && completedProjectDurationNanos > 0L) {
            return Math.max(1L, completedProjectDurationNanos / completedCount);
        }
        if (activeProjectStartNanos > 0L) {
            final long activeElapsed = now - activeProjectStartNanos;
            return Math.max(0L, activeElapsed);
        }
        return 0L;
    }

    private String formatDuration(final Duration duration) {
        final long totalSeconds = Math.max(0L, duration.toSeconds());
        final long hours = totalSeconds / 3600L;
        final long minutes = (totalSeconds % 3600L) / 60L;
        final long seconds = totalSeconds % 60L;

        if (hours > 0L) {
            return String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds);
    }

    private void startTitleUpdater() {
        if (!titleEnabled || totalProjects <= 0 || titleUpdater != null) {
            return;
        }

        final ThreadFactory threadFactory = runnable -> {
            final Thread thread = new Thread(runnable, "wt-progress-title-updater");
            thread.setDaemon(true);
            return thread;
        };

        titleUpdater = Executors.newSingleThreadScheduledExecutor(threadFactory);
        titleUpdater.scheduleAtFixedRate(this::emitPeriodicTitleUpdate, 1L, 1L, TimeUnit.SECONDS);
    }

    private void stopTitleUpdater() {
        if (titleUpdater == null) {
            return;
        }

        titleUpdater.shutdownNow();
        titleUpdater = null;
    }

    private void emitPeriodicTitleUpdate() {
        synchronized (lock) {
            if (!sessionActive || totalProjects <= 0) {
                return;
            }
            emitTitle(buildTitle(System.nanoTime()));
        }
    }

    private void resetTerminalState() {
        if (!sessionActive) {
            return;
        }

        if (clearOnEnd) {
            emitProgress(STATE_HIDE, 0);
        }
        if (titleEnabled) {
            emitTitle(titleResetValue);
        }
    }

    private void reloadConfiguration(final MavenSession session) {
        debugEnabled = readBooleanProperty(session, DEBUG_ENABLED_PROPERTY, false);
        traceEnabled = readBooleanProperty(session, TRACE_ENABLED_PROPERTY, false);
        enabled = readBooleanProperty(session, ENABLED_PROPERTY, isWindowsTerminalEnvironment()) || debugEnabled;
        includePomProjects = readBooleanProperty(session, INCLUDE_POM_PROJECTS_PROPERTY, false);
        clearOnEnd = readBooleanProperty(session, CLEAR_ON_END_PROPERTY, true);
        titleEnabled = debugEnabled || readBooleanProperty(session, TITLE_ENABLED_PROPERTY, true);
        titlePrefix = readStringProperty(session, TITLE_PREFIX_PROPERTY, "Maven build");
        titleResetValue = readStringProperty(session, TITLE_RESET_VALUE_PROPERTY, "");
        debugTitle = readStringProperty(session, DEBUG_TITLE_PROPERTY, "WT progress debug");
    }

    private boolean readBooleanProperty(final MavenSession session, final String name, final boolean defaultValue) {
        return Boolean.parseBoolean(readStringProperty(session, name, Boolean.toString(defaultValue)));
    }

    private String readStringProperty(final MavenSession session, final String name, final String defaultValue) {
        final String userValue = readProperty(session.getUserProperties(), name);
        if (userValue != null) {
            return userValue;
        }

        final String systemValue = readProperty(session.getSystemProperties(), name);
        if (systemValue != null) {
            return systemValue;
        }

        return System.getProperty(name, defaultValue);
    }

    private String readProperty(final Properties properties, final String name) {
        final String value = properties.getProperty(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }

    private boolean isWindowsTerminalEnvironment() {
        return hasText(System.getenv("WT_SESSION"))
            || hasText(System.getenv("WT_PROFILE_ID"))
            || "Windows_Terminal".equalsIgnoreCase(System.getenv("TERM_PROGRAM"))
            || "Windows_Terminal".equalsIgnoreCase(System.getProperty("TERM_PROGRAM"));
    }

    private boolean hasText(final String value) {
        return value != null && !value.isBlank();
    }

    private void trace(final String message) {
        if (traceEnabled) {
            System.err.println("[wt-progress] " + message);
        }
    }

    private void runDebugProbe() {
        System.err.println("[wt-progress] debug probe enabled; emitting title and progress test sequences");
        emitProgress(STATE_DEFAULT, 0);
        emitTitle(debugTitle + " | title probe");
        emitProgress(STATE_DEFAULT, 50);
        emitTitle(debugTitle + " | progress probe");
        emitProgress(STATE_DEFAULT, 100);
        emitTitle(debugTitle + " | complete");
    }

    private String projectKey(final MavenProject project) {
        return project.getGroupId() + ":" + project.getArtifactId() + ":" + project.getVersion();
    }

    private void resetState() {
        completedProjects.clear();
        buildFailed = false;
        sessionActive = false;
        totalProjects = 0;
        lastState = -1;
        lastPercent = -1;
        sessionStartNanos = 0L;
        completedProjectDurationNanos = 0L;
        activeProjectStartNanos = 0L;
        activeProjectKey = null;
        activeProjectLabel = null;
        lastTitle = null;
    }
}
