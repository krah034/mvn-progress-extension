package de.arvato.systems.build.progress;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.eventspy.EventSpy;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.project.MavenProject;

@Named("windows-terminal-progress")
@Singleton
public final class WindowsTerminalProgressEventSpy implements EventSpy {

    private static final String ENABLED_PROPERTY = "wt.progress.enabled";
    private static final String INCLUDE_POM_PROJECTS_PROPERTY = "wt.progress.includePomProjects";
    private static final String CLEAR_ON_END_PROPERTY = "wt.progress.clearOnEnd";
    private static final int STATE_HIDE = 0;
    private static final int STATE_DEFAULT = 1;
    private static final int STATE_ERROR = 2;

    private final Object lock = new Object();
    private final Set<String> completedProjects = new LinkedHashSet<>();

    private boolean enabled;
    private boolean includePomProjects;
    private boolean clearOnEnd;
    private boolean buildFailed;
    private int totalProjects;
    private int lastState = -1;
    private int lastPercent = -1;

    @Override
    public void init(final Context context) {
        enabled = readBooleanProperty(ENABLED_PROPERTY, System.getenv("WT_SESSION") != null);
        includePomProjects = readBooleanProperty(INCLUDE_POM_PROJECTS_PROPERTY, false);
        clearOnEnd = readBooleanProperty(CLEAR_ON_END_PROPERTY, false);
    }

    @Override
    public void onEvent(final Object event) {
        if (!(event instanceof ExecutionEvent executionEvent) || !enabled) {
            return;
        }

        switch (executionEvent.getType()) {
            case SessionStarted -> onSessionStarted(executionEvent.getSession());
            case ProjectSucceeded -> onProjectCompleted(executionEvent.getProject(), false);
            case ProjectFailed -> onProjectCompleted(executionEvent.getProject(), true);
            case SessionEnded -> onSessionEnded();
            default -> {
                // Ignore all other Maven events.
            }
        }
    }

    @Override
    public void close() {
        synchronized (lock) {
            resetState();
        }
    }

    private void onSessionStarted(final MavenSession session) {
        synchronized (lock) {
            completedProjects.clear();
            buildFailed = false;
            totalProjects = trackedProjects(session).size();
            lastState = -1;
            lastPercent = -1;
            if (totalProjects > 0) {
                emitProgress(STATE_DEFAULT, 0);
            }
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

            buildFailed = buildFailed || failed;
            emitProgress(buildFailed ? STATE_ERROR : STATE_DEFAULT, calculatePercent());
        }
    }

    private void onSessionEnded() {
        synchronized (lock) {
            if (totalProjects <= 0) {
                return;
            }

            emitProgress(buildFailed ? STATE_ERROR : STATE_DEFAULT, 100);
            if (clearOnEnd) {
                emitProgress(STATE_HIDE, 0);
            }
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

    private void emitProgress(final int state, final int percent) {
        final int boundedPercent = Math.max(0, Math.min(100, percent));
        if (state == lastState && boundedPercent == lastPercent) {
            return;
        }

        System.out.print("\u001B]9;4;" + state + ";" + boundedPercent + "\u0007");
        System.out.flush();
        lastState = state;
        lastPercent = boundedPercent;
    }

    private boolean readBooleanProperty(final String name, final boolean defaultValue) {
        return Boolean.parseBoolean(System.getProperty(name, Boolean.toString(defaultValue)));
    }

    private String projectKey(final MavenProject project) {
        return project.getGroupId() + ":" + project.getArtifactId() + ":" + project.getVersion();
    }

    private void resetState() {
        completedProjects.clear();
        buildFailed = false;
        totalProjects = 0;
        lastState = -1;
        lastPercent = -1;
    }
}

